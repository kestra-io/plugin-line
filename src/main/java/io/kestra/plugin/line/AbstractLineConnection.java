package io.kestra.plugin.line;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import com.linecorp.bot.client.base.ApiClientBuilder;
import com.linecorp.bot.client.base.http.HttpAuthenticator;
import com.linecorp.bot.client.base.http.HttpInterceptor;
import com.linecorp.bot.messaging.client.MessagingApiClient;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.models.tasks.VoidOutput;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;
import okhttp3.Credentials;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractLineConnection extends Task implements RunnableTask<VoidOutput> {
    @Schema(
        title = "Options",
        description = """
            The options to set to customize the HTTP client, including timeouts, headers and an optional proxy"""
    )
    @PluginProperty(dynamic = true, group = "advanced")
    protected RequestOptions options;

    /** The LINE SDK defaults to 10s. Kept at the read-idle ceiling Kestra's HTTP client applied before the migration. */
    static final Duration DEFAULT_READ_TIMEOUT = Duration.ofMinutes(5);

    /** Built per run rather than cached, so a channel access token is never held in a long-lived map. */
    protected MessagingApiClient messagingApiClient(
        RunContext runContext,
        String channelAccessToken,
        URI apiEndpoint) throws IllegalVariableEvaluationException {
        var builder = MessagingApiClient.builder(channelAccessToken)
            .apiEndPoint(apiEndpoint)
            .readTimeout(DEFAULT_READ_TIMEOUT);

        if (this.options == null) {
            return builder.build();
        }

        var rConnectTimeout = runContext.render(this.options.getConnectTimeout()).as(Duration.class);
        if (rConnectTimeout.isPresent()) {
            builder.connectTimeout(rConnectTimeout.get());
        }

        var rReadTimeout = runContext.render(this.options.getReadTimeout()).as(Duration.class);
        if (rReadTimeout.isPresent()) {
            builder.readTimeout(rReadTimeout.get());
        }

        if (this.options.getHeaders() != null) {
            var rHeaders = runContext.render(this.options.getHeaders())
                .asMap(String.class, String.class);

            if (rHeaders != null && !rHeaders.isEmpty()) {
                builder.addInterceptor(headerInterceptor(rHeaders));
            }
        }

        applyProxy(runContext, builder);

        return builder.build();
    }

    private void applyProxy(RunContext runContext, ApiClientBuilder<?> builder) throws IllegalVariableEvaluationException {
        var proxy = this.options.getProxy();
        if (proxy == null) {
            return;
        }

        var rAddress = runContext.render(proxy.getAddress()).as(String.class).filter(a -> !a.isBlank());
        if (rAddress.isEmpty()) {
            return;
        }

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("`options.proxy.address` is set but `options.proxy.type` is DIRECT: set `options.proxy.type` to HTTP or SOCKS.");
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("`options.proxy.port` is required when `options.proxy.address` is set."));

        if (rPort < 1 || rPort > 65535) {
            throw new IllegalArgumentException("`options.proxy.port` must be between 1 and 65535, got " + rPort + ".");
        }

        var rUsername = runContext.render(proxy.getUsername()).as(String.class).filter(u -> !u.isEmpty());
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).filter(p -> !p.isEmpty());

        if (rUsername.isPresent() != rPassword.isPresent()) {
            throw new IllegalArgumentException("`options.proxy.username` and `options.proxy.password` must be set together.");
        }
        if (rUsername.isPresent() && rType == Proxy.Type.SOCKS) {
            throw new IllegalArgumentException(
                "Proxy authentication is only supported for HTTP proxies: remove `options.proxy.username` and `options.proxy.password`, or set `options.proxy.type` to HTTP."
            );
        }

        builder.proxy(new Proxy(rType, InetSocketAddress.createUnresolved(rAddress.get(), rPort)));

        if (rUsername.isPresent()) {
            builder.proxyAuthenticator(proxyAuthenticator(rUsername.get(), rPassword.get(), rAddress.get() + ":" + rPort));
        }

        runContext.logger().debug("Sending LINE requests through {} proxy {}:{}", rType, rAddress.get(), rPort);
    }

    /** OkHttp's async path rethrows unchecked exceptions on its dispatcher thread; only an IOException reaches the caller's future. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    /** Gives up on the second 407: re-sending the same credentials would only loop until OkHttp's follow-up cap. */
    private static HttpAuthenticator proxyAuthenticator(String username, String password, String proxyLabel) {
        return response ->
        {
            var request = response.request();
            var alreadyAuthenticated = request.headers().keySet().stream()
                .anyMatch(name -> "Proxy-Authorization".equalsIgnoreCase(name));

            if (alreadyAuthenticated) {
                throw sneakyThrow(
                    new IOException(
                        "Proxy authentication failed (HTTP 407) on proxy " + proxyLabel + ": check options.proxy.username and options.proxy.password"
                    )
                );
            }

            return request.newBuilder()
                .addHeader("Proxy-Authorization", Credentials.basic(username, password, StandardCharsets.UTF_8))
                .build();
        };
    }

    private static HttpInterceptor headerInterceptor(Map<String, String> headers) {
        return chain ->
        {
            var request = chain.request().newBuilder();
            headers.forEach(request::addHeader);

            return chain.proceed(request.build());
        };
    }

    @Getter
    @Builder
    public static class RequestOptions {
        @Schema(title = "The time allowed to establish a connection to the server before failing")
        @PluginProperty(group = "execution")
        private final Property<Duration> connectTimeout;

        @Schema(title = "The maximum time allowed for reading data from the server before failing")
        @Builder.Default
        @PluginProperty(group = "execution")
        private final Property<Duration> readTimeout = Property.ofValue(DEFAULT_READ_TIMEOUT);

        @Schema(
            title = "The time allowed for a read connection to remain idle before closing it",
            description = "No longer applied. The LINE SDK's HTTP client has no separate read-idle timeout; use `readTimeout` instead.",
            deprecated = true
        )
        @Builder.Default
        @PluginProperty(group = "execution")
        private final Property<Duration> readIdleTimeout = Property.ofValue(Duration.of(5, ChronoUnit.MINUTES));

        @Schema(
            title = "The time an idle connection can remain in the client's connection pool before being closed",
            description = "No longer applied. Connection pooling is managed by the LINE SDK.",
            deprecated = true
        )
        @Builder.Default
        @PluginProperty(group = "execution")
        private final Property<Duration> connectionPoolIdleTimeout = Property.ofValue(Duration.ofSeconds(0));

        @Schema(
            title = "The maximum content length of the response",
            description = "No longer applied. LINE broadcast responses are a fixed small JSON payload.",
            deprecated = true
        )
        @Builder.Default
        @PluginProperty(group = "execution")
        private final Property<Integer> maxContentLength = Property.ofValue(1024 * 1024 * 10);

        @Schema(
            title = "The default charset for the request",
            description = "No longer applied. The LINE Messaging API is UTF-8 only.",
            deprecated = true
        )
        @Builder.Default
        @PluginProperty(group = "advanced")
        private final Property<Charset> defaultCharset = Property.ofValue(StandardCharsets.UTF_8);

        @Schema(
            title = "Proxy",
            description = """
                Route requests to the LINE API through a proxy. Set `type: HTTP` (or `SOCKS`), `address` and `port`; `type` defaults to `DIRECT` and must be set to `HTTP` or `SOCKS` whenever `address` is set.
                Add `username` and `password` for Basic proxy authentication (HTTP proxies only).
                An explicit proxy takes precedence over the JVM proxy settings. Leave it unset to keep the default behaviour.
                """
        )
        @PluginProperty(group = "connection")
        private final ProxyConfiguration proxy;

        @Schema(
            title = "HTTP headers",
            description = "HTTP headers to include in the request"
        )
        @PluginProperty(group = "advanced")
        public Property<Map<String, String>> headers;
    }
}
