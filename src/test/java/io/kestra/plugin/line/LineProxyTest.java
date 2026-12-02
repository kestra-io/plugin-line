package io.kestra.plugin.line;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class LineProxyTest {
    private static final String USERNAME = "kestra";
    private static final String PASSWORD = "s3cr3t-p4ss";

    @Inject
    private RunContextFactory runContextFactory;

    private HttpServer proxy;
    private volatile boolean acceptAnonymous;
    private final List<String> seenAuthorizations = new CopyOnWriteArrayList<>();
    private final List<String> seenPaths = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startProxy() throws IOException {
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange ->
        {
            var authorization = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            seenAuthorizations.add(String.valueOf(authorization));
            seenPaths.add(exchange.getRequestURI().getPath());
            exchange.getRequestBody().readAllBytes();

            var expected = "Basic " + Base64.getEncoder().encodeToString((USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            if (expected.equals(authorization) || (acceptAnonymous && authorization == null)) {
                var body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.getResponseHeaders().add("x-line-request-id", "req-1");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                exchange.sendResponseHeaders(407, -1);
            }
            exchange.close();
        });
        proxy.start();
    }

    @AfterEach
    void stopProxy() {
        proxy.stop(0);
    }

    @Test
    void authenticatedProxy_retriesOnceWithCredentials() throws Exception {
        broadcast(proxyConfig(Proxy.Type.HTTP, USERNAME, PASSWORD));

        assertThat(seenAuthorizations, hasSize(2));
        assertThat(seenAuthorizations.getFirst(), is("null"));
        assertThat(seenAuthorizations.get(1), containsString("Basic "));
        assertThat(seenPaths, contains("/v2/bot/message/broadcast", "/v2/bot/message/broadcast"));
    }

    @Test
    void proxyWithoutCredentials_sendsNoProxyAuthorization() throws Exception {
        acceptAnonymous = true;

        broadcast(proxyConfig(Proxy.Type.HTTP, null, null));

        assertThat(seenAuthorizations, contains("null"));
        assertThat(seenPaths, hasSize(1));
    }

    @Test
    void portOutOfRange_isRejected() {
        var config = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(70000))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> broadcast(config));
        assertThat(e.getMessage(), containsString("options.proxy.port"));
        assertThat(e.getMessage(), containsString("1 and 65535"));
    }

    @Test
    void wrongCredentials_failFastWithoutLeakingPassword() {
        var e = assertThrows(
            Exception.class,
            () -> broadcast(proxyConfig(Proxy.Type.HTTP, USERNAME, "wrong-p4ss"))
        );

        var message = String.valueOf(e.getMessage()) + String.valueOf(e.getCause());
        assertThat(message, containsString("Proxy authentication failed (HTTP 407)"));
        assertThat(message, not(containsString("canceled due to")));
        assertThat(message, not(containsString("wrong-p4ss")));
        assertThat(seenAuthorizations, hasSize(2));
    }

    @Test
    void directTypeWithAddress_isRejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> broadcast(proxyConfig(Proxy.Type.DIRECT, null, null)));
        assertThat(e.getMessage(), containsString("HTTP or SOCKS"));
    }

    @Test
    void missingPort_isRejected() {
        var config = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> broadcast(config));
        assertThat(e.getMessage(), containsString("options.proxy.port"));
    }

    @Test
    void usernameWithoutPassword_isRejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> broadcast(proxyConfig(Proxy.Type.HTTP, USERNAME, null)));
        assertThat(e.getMessage(), containsString("must be set together"));
    }

    @Test
    void socksWithCredentials_isRejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> broadcast(proxyConfig(Proxy.Type.SOCKS, USERNAME, PASSWORD)));
        assertThat(e.getMessage(), containsString("only supported for HTTP"));
    }

    @Test
    void renderedProxyFields_stillAuthenticate() throws Exception {
        var config = ProxyConfiguration.builder()
            .type(Property.ofExpression("{{ proxyType }}"))
            .address(Property.ofExpression("{{ proxyHost }}"))
            .port(Property.ofExpression("{{ proxyPort }}"))
            .username(Property.ofExpression("{{ proxyUser }}"))
            .password(Property.ofExpression("{{ proxyPass }}"))
            .build();

        broadcast(
            config,
            "http://127.0.0.1:1",
            Map.of(
                "proxyType", "HTTP",
                "proxyHost", "127.0.0.1",
                "proxyPort", proxy.getAddress().getPort(),
                "proxyUser", USERNAME,
                "proxyPass", PASSWORD
            )
        );

        assertThat(seenAuthorizations, hasSize(2));
    }

    @Test
    void blankAddress_leavesProxyOff() throws Exception {
        var target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange ->
        {
            exchange.getRequestBody().readAllBytes();
            var body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();

        try {
            var config = ProxyConfiguration.builder()
                .type(Property.ofValue(Proxy.Type.HTTP))
                .address(Property.ofExpression("{{ blank }}"))
                .port(Property.ofValue(proxy.getAddress().getPort()))
                .build();

            broadcast(config, "http://127.0.0.1:" + target.getAddress().getPort(), Map.of("blank", ""));

            assertThat(seenAuthorizations, hasSize(0));
        } finally {
            target.stop(0);
        }
    }

    private ProxyConfiguration proxyConfig(Proxy.Type type, String username, String password) {
        var builder = ProxyConfiguration.builder()
            .type(Property.ofValue(type))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxy.getAddress().getPort()));

        if (username != null) {
            builder.username(Property.ofValue(username));
        }
        if (password != null) {
            builder.password(Property.ofValue(password));
        }

        return builder.build();
    }

    private void broadcast(ProxyConfiguration proxyConfiguration) throws Exception {
        broadcast(proxyConfiguration, "http://127.0.0.1:1", Map.of());
    }

    private void broadcast(ProxyConfiguration proxyConfiguration, String url, Map<String, Object> variables) throws Exception {
        var task = ProxiedBroadcast.builder()
            .id(IdUtils.create())
            .type(ProxiedBroadcast.class.getName())
            .url(Property.ofValue(url))
            .channelAccessToken(Property.ofValue("token"))
            .textBody(Property.ofValue("hello"))
            .options(AbstractLineConnection.RequestOptions.builder().proxy(proxyConfiguration).build())
            .build();

        task.run(runContextFactory.of(variables));
    }

    @SuperBuilder
    @ToString
    @EqualsAndHashCode
    @Getter
    @NoArgsConstructor
    public static class ProxiedBroadcast extends LineTemplate {
    }
}
