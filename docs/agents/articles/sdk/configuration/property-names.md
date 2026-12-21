# SDK property names

Start with `/docs/sdk/configuration` for source precedence and application setup.

Use the property-style spelling for SDK settings. The existing uppercase spelling remains accepted by the owning
SDK reader, including with exact custom/fixture sources and JVM `-D` properties. Built-in environment and file
sources also translate property-style lookups to environment names. Existing camelCase settings are unchanged.
These corrections are independent of `fluxzero.defaults.version`.

## Selection

Each owning reader tries the preferred property name, its uppercase spelling, and then existing legacy names in
order. Each attempt uses that component's existing property source chain. This preserves name-before-source
precedence: a preferred namespace in a file still beats a legacy project-ID in the environment. If both spellings
occur in the same file, the exact property spelling wins. This does not reorder merged configuration files or
change arbitrary `PropertySource.get(String)` lookups. A value is parsed only after selection, with the existing
parser/default; an empty value is not generally equivalent to absence.

For WebSocket clients the URL order is `fluxzero.base-url` / `FLUXZERO_BASE_URL`, then `flux.base-url` /
`FLUX_BASE_URL`. Application name and ID keep their `FLUXZERO_*` before `FLUX_*` order. Namespace keeps
`FLUXZERO_NAMESPACE`, `FLUXZERO_PROJECT_ID`, then `FLUX_PROJECT_ID`, each preceded by its property spelling.
The proxy additionally keeps its existing `FLUX_URL` and `PROJECT_ID` aliases; these are not added to the SDK
client. The proxy's application name still uses only the preferred `FLUXZERO_APPLICATION_NAME` setting.

Client builders, `ClientConfig.fromProperties(...)` and Spring client selection accept the same connection names.
Explicit programmatic values keep precedence. `LocalClient` continues to use its default source for its own identity;
this change does not give it another application's properties. Bootstrap `ENVIRONMENT`, `ENCRYPTION_KEY` and
`FLUXZERO_CONFIG_LOCATIONS` retain their separate existing behavior and timing. Only local locations prefixed with `watch:` opt into live property lookups.

## Name reference

The reader remains the owner of the default, units and lifecycle. Proxy-only settings apply to the proxy;
`fluxzero.port` applies to Test Server. The search async settings configure the process-level fallback executor.
This table does not imply that production Runtime accepts SDK-only settings.

| Property spelling | Existing uppercase spelling |
| --- | --- |
| `fluxzero.base-url` | `FLUXZERO_BASE_URL` |
| `flux.base-url` | `FLUX_BASE_URL` |
| `flux.url` | `FLUX_URL` |
| `fluxzero.application.name` | `FLUXZERO_APPLICATION_NAME` |
| `flux.application.name` | `FLUX_APPLICATION_NAME` |
| `fluxzero.application.id` | `FLUXZERO_APPLICATION_ID` |
| `flux.application.id` | `FLUX_APPLICATION_ID` |
| `fluxzero.namespace` | `FLUXZERO_NAMESPACE` |
| `fluxzero.project.id` | `FLUXZERO_PROJECT_ID` |
| `flux.project.id` | `FLUX_PROJECT_ID` |
| `project.id` | `PROJECT_ID` |
| `fluxzero.proxy.port` | `FLUXZERO_PROXY_PORT` |
| `proxy.port` | `PROXY_PORT` |
| `proxy.health.endpoint` | `PROXY_HEALTH_ENDPOINT` |
| `proxy.readiness.endpoint` | `PROXY_READINESS_ENDPOINT` |
| `fluxzero.port` | `FLUXZERO_PORT` |
| `flux.port` | `FLUX_PORT` |
| `fluxzero.log.retention` | `FLUXZERO_LOG_RETENTION` |
| `fluxzero.cors.domains` | `FLUXZERO_CORS_DOMAINS` |
| `fluxzero.max-in-flight-websocket-bytes` | `FLUXZERO_MAX_IN_FLIGHT_WEBSOCKET_BYTES` |
| `fluxzero.websocket.runtime.maxConcurrency` | `FLUXZERO_WEBSOCKET_RUNTIME_MAX_CONCURRENCY` |
| `fluxzero.websocket.runtime.maxRetainedMessages` | `FLUXZERO_WEBSOCKET_RUNTIME_MAX_RETAINED_MESSAGES` |
| `fluxzero.websocket.runtime.maxRetainedBytes` | `FLUXZERO_WEBSOCKET_RUNTIME_MAX_RETAINED_BYTES` |
| `fluxzero.proxy.metrics-enabled` | `FLUXZERO_PROXY_METRICS_ENABLED` |
| `fluxzero.proxy.forward.max-concurrent-requests` | `FLUXZERO_PROXY_FORWARD_MAX_CONCURRENT_REQUESTS` |
| `fluxzero.proxy.forward.max-outstanding-requests` | `FLUXZERO_PROXY_FORWARD_MAX_OUTSTANDING_REQUESTS` |
| `fluxzero.proxy.forward.batch-completion-grace-millis` | `FLUXZERO_PROXY_FORWARD_BATCH_COMPLETION_GRACE_MILLIS` |
| `fluxzero.proxy.jwks-url` | `FLUXZERO_PROXY_JWKS_URL` |
| `fluxzero.proxy.namespace-header-mode` | `FLUXZERO_PROXY_NAMESPACE_HEADER_MODE` |
| `fluxzero.proxy.drain-delay-millis` | `FLUXZERO_PROXY_DRAIN_DELAY_MILLIS` |
| `fluxzero.proxy.shutdown-timeout-millis` | `FLUXZERO_PROXY_SHUTDOWN_TIMEOUT_MILLIS` |
| `fluxzero.proxy.max-request-body-size` | `FLUXZERO_PROXY_MAX_REQUEST_BODY_SIZE` |
| `fluxzero.proxy.max-multipart-request-body-size` | `FLUXZERO_PROXY_MAX_MULTIPART_REQUEST_BODY_SIZE` |
| `fluxzero.proxy.max-header-size` | `FLUXZERO_PROXY_MAX_HEADER_SIZE` |
| `fluxzero.proxy.idle-timeout-millis` | `FLUXZERO_PROXY_IDLE_TIMEOUT_MILLIS` |
| `fluxzero.proxy.max-threads` | `FLUXZERO_PROXY_MAX_THREADS` |
| `fluxzero.proxy.min-threads` | `FLUXZERO_PROXY_MIN_THREADS` |
| `fluxzero.proxy.use-virtual-threads` | `FLUXZERO_PROXY_USE_VIRTUAL_THREADS` |
| `fluxzero.proxy.max-in-flight-web-requests` | `FLUXZERO_PROXY_MAX_IN_FLIGHT_WEB_REQUESTS` |
| `fluxzero.proxy.max-pending-websocket-sends` | `FLUXZERO_PROXY_MAX_PENDING_WEBSOCKET_SENDS` |
| `fluxzero.proxy.websocket-idle-timeout-millis` | `FLUXZERO_PROXY_WEBSOCKET_IDLE_TIMEOUT_MILLIS` |
| `fluxzero.proxy.websocket-ping-delay-millis` | `FLUXZERO_PROXY_WEBSOCKET_PING_DELAY_MILLIS` |
| `fluxzero.proxy.websocket-ping-timeout-millis` | `FLUXZERO_PROXY_WEBSOCKET_PING_TIMEOUT_MILLIS` |
| `fluxzero.proxy.compression-algorithms` | `FLUXZERO_PROXY_COMPRESSION_ALGORITHMS` |
| `fluxzero.proxy.request-timeout-seconds` | `FLUXZERO_PROXY_REQUEST_TIMEOUT_SECONDS` |
| `fluxzero.proxy.segment-header` | `FLUXZERO_PROXY_SEGMENT_HEADER` |
| `fluxzero.proxy.request-chunking-enabled` | `FLUXZERO_PROXY_REQUEST_CHUNKING_ENABLED` |
| `fluxzero.proxy.request-chunk-size` | `FLUXZERO_PROXY_REQUEST_CHUNK_SIZE` |
| `fluxzero.task.id` | `FLUXZERO_TASK_ID` |
| `fluxzero.client.id` | `FLUXZERO_CLIENT_ID` |
| `flux.task.id` | `FLUX_TASK_ID` |
| `flux.client.id` | `FLUX_CLIENT_ID` |
| `fluxzero.search.async.threads` | `FLUXZERO_SEARCH_ASYNC_THREADS` |
| `fluxzero.search.async.queue-size` | `FLUXZERO_SEARCH_ASYNC_QUEUE_SIZE` |
| `fluxzero.websocket.result.diagnostics` | `FLUXZERO_WEBSOCKET_RESULT_DIAGNOSTICS` |
| `fluxzero.websocket.result.timing-metrics-enabled` | `FLUXZERO_WEBSOCKET_RESULT_TIMING_METRICS_ENABLED` |
