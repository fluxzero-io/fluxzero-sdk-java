# Application client lifecycle

When the Spring context closes, the Fluxzero instance that Spring created shuts down at the context-closed event, before Spring stops lifecycle components (scheduled tasks, an embedded web server) and before any bean is destroyed: tracking closes with its bounded grace periods while handlers and their dependencies are still available, `Fluxzero.beforeShutdown(Runnable)` tasks run and can still publish and reach local handlers, then the gateways and `Client` close and the Spring-managed handlers are removed. Tracked handlers of the same application no longer consume during `beforeShutdown`, so do not wait there for their results. Afterwards a request, or a message dispatched through a gateway, fails explicitly (caused by an `IllegalStateException`) instead of reaching the Runtime; the in-memory client rejects gateway dispatch the same way, while its in-memory stores stay usable. `FluxzeroLogbackAppender` stops reporting warnings and errors to an instance from that instance's `beforeShutdown` phase on; other log appenders still receive them. Do not use Fluxzero from `@PreDestroy` or `DisposableBean.destroy()`; register that cleanup with `beforeShutdown`. An application-provided `Fluxzero` bean keeps its own lifecycle.

## Controlled shutdown

`Fluxzero.close()` calls `Client.prepareShutdown()` before application cleanup and consumer drain. WebSocket clients
then suppress ingress-stall/recovery monitoring and stall-triggered closure, including existing and new namespace
clients, while preserving transport, pending results and other diagnostics. Direct lifecycle owners can call
`prepareShutdown()` before their own drain and `shutDown()` afterwards. Custom clients inherit a no-op preparation
hook and must keep resources usable until shutdown. This lifecycle is the same for Java and Kotlin.
