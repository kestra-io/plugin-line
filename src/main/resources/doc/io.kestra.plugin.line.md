# How to use the LINE plugin

Send messages and execution summaries to LINE channels from Kestra flows.

## Authentication

Set `channelAccessToken` to your LINE channel access token (issued in the LINE Developers console under your Messaging API channel). Store it in a [secret](https://kestra.io/docs/concepts/secret).

## Tasks

`LineExecution` sends a structured execution summary including status, duration, and an execution link to a LINE channel, and is designed for use with a [Flow trigger](https://kestra.io/docs/workflow-components/triggers) in a dedicated monitoring namespace that watches other namespaces for failures.

## Proxy

To reach the LINE API through a proxy, set `options.proxy`:

```yaml
options:
  proxy:
    type: HTTP
    address: proxy.example.com
    port: 3128
    username: "{{ secret('PROXY_USERNAME') }}"
    password: "{{ secret('PROXY_PASSWORD') }}"
```

`username` and `password` are optional and enable Basic proxy authentication; set both or neither, and store them in [secrets](https://kestra.io/docs/concepts/secret).

- `type` defaults to `DIRECT` (no proxy), so it must be set to `HTTP` or `SOCKS` whenever `address` is set. `port` is required with `address`.
- Authentication is supported for HTTP proxies only, not SOCKS.
- An explicit proxy takes precedence over the JVM proxy settings. Without `options.proxy`, the JVM settings still apply.
