Fluxzero apps usually run as Spring Boot applications on Java 25 or newer. If the project does not already have Fluxzero in the build, read project setup first and add the Maven/Gradle dependencies, BOM, annotation processing, and test runtime before writing domain code.

```java
@SpringBootApplication
@Import(FluxzeroSpringConfig.class)
public class MyApp {
    public static void main(String[] args) {
        SpringApplication.run(MyApp.class, args);
    }
}
```

Recent SDKs can load `FluxzeroSpringConfig` through Spring Boot auto-configuration. Keep the explicit `@Import` only when auto-configuration is disabled or the app uses a custom Spring context.

Property precedence is:

1. Environment variables such as `FLUXZERO_BASE_URL`.
2. System properties such as `-Dfluxzero.base-url=...`.
3. Extra locations from `FLUXZERO_CONFIG_LOCATIONS` or `fluxzero.config.locations`.
4. `application-{environment}.properties` selected by `ENVIRONMENT`.
5. `application.properties`.
6. Fluxzero defaults from classpath `fluxzero.json` and `fluxzero.properties`.
7. Spring Environment as the final fallback when Spring Boot is active.

`FLUXZERO_CONFIG_LOCATIONS` accepts comma-separated `file:/path/to/config.properties`, plain file paths, and `classpath:config.properties` locations. Later locations override earlier ones.
Use `optional:` to allow a missing file. Use `watch:` or `watch:optional:` for
live property lookups on individual local files. See `/docs/sdk/configuration/properties`.

Use `fluxzero.base-url`, `fluxzero.application.name`, `fluxzero.namespace`, `fluxzero.application.id`,
`fluxzero.task.id` and `fluxzero.client.id` for the core client settings. Their uppercase environment/file/JVM
spellings remain supported. The same names drive explicit client configuration, builder defaults, Spring client
selection and applicable proxy settings. Preferred names still precede legacy names across the source chain:
for example, a file namespace wins over an environment project-ID alias. Read
`/docs/sdk/configuration/property-names` for exact spellings and component scope.
Other core settings include `ENCRYPTION_KEY` and `fluxzero.defaults.version`.
The task ID identifies the platform task and supplies `$taskId` correlation metadata; the client ID uniquely identifies
a process/client instance. By default the latter contains a task-ID prefix and a UUID, or just a random UUID when
there is no task ID. Do not use task identity as an exact client-readiness identity.

Use `fluxzero.serialization.typeAliases` or `FLUXZERO_SERIALIZATION_TYPE_ALIASES` for compatible serialized
class/package renames. Configure the complete list through the usual property sources; read type aliases for ordering
with upcasters and programmatic overrides.

`FLUXZERO_NAMESPACE` is app-wide by default. It scopes runtime interactions across messaging, tracking, event store, documents, and search unless a specific operation overrides it.

To discover initialized namespaces, call `fluxzero.client().getNamespaces()` in Java or Kotlin; it returns a
`CompletableFuture<List<String>>` sorted without duplicates. This is the connected Runtime's environment-wide
inventory across its ordinary and search databases, including inactive namespaces. It does not create namespaces
and is not an authorization list. Unrelated PostgreSQL and other applications' Flyway schemas are excluded.
The Runtime and deployment route must support `/namespaces`; older Runtimes do not. `LocalClient` discovers only
namespaces created within its root client; Test Server inventories its own initialized namespaces, in memory.
Custom clients default to an explicitly failed future until they implement discovery.


Spring client selection prefers a user-provided `Client`, then a `WebSocketClient.ClientConfig`, then URL/name properties such as `FLUXZERO_BASE_URL` and `FLUXZERO_APPLICATION_NAME`; otherwise it falls back to the in-memory local client.

Spring auto-configuration registers annotated handlers, upcasters, downcasters, user providers, and other SDK integration beans in normal Spring Boot apps. Use a `FluxzeroCustomizer` when the app needs to adjust the default client/builder instead of forking setup code.

When the Spring context closes, the Fluxzero instance that Spring created shuts down at the context-closed event, before Spring stops lifecycle components (scheduled tasks, an embedded web server) and before any bean is destroyed: tracking closes with its bounded grace periods while handlers and their dependencies are still available, `Fluxzero.beforeShutdown(Runnable)` tasks run and can still publish and reach local handlers, then the gateways and `Client` close and the Spring-managed handlers are removed. Tracked handlers of the same application no longer consume during `beforeShutdown`, so do not wait there for their results. Afterwards a request, or a message dispatched through a gateway, fails explicitly (caused by an `IllegalStateException`) instead of reaching the Runtime; the in-memory client rejects gateway dispatch the same way, while its in-memory stores stay usable. `FluxzeroLogbackAppender` stops reporting warnings and errors to an instance from that instance's `beforeShutdown` phase on; other log appenders still receive them. Do not use Fluxzero from `@PreDestroy` or `DisposableBean.destroy()`; register that cleanup with `beforeShutdown`. An application-provided `Fluxzero` bean keeps its own lifecycle.

`DefaultFluxzero.builder()` is for infrastructure-level tuning: custom property resolvers, validator, consumer defaults, replay behavior, secondary behavior, correlation, host metrics, web request forwarding, and fetch byte limits. Keep these settings centralized near application bootstrap.

`IdentityProvider.defaultIdentityProvider` selects the first ServiceLoader provider using the context class loader
of the thread that first accesses the field, with `UuidFactory` as fallback. The selected instance is shared;
constructing a provider directly does not trigger that discovery. Use `replaceIdentityProvider(...)` for an
application-specific provider. This contract is the same for Java and Kotlin.

The builder initializes its default task scheduler only on `taskScheduler()` access or `build(...)`.
Use `replaceTaskScheduler(...)` before that to supply a scheduler without starting an unused default.
Closing the built Fluxzero instance shuts down the selected scheduler.

Use `application.properties`, environment variables, and runtime configuration for deploy-specific values. Access them through `ApplicationProperties.getProperty(...)`, its default-value overload, or `ApplicationProperties.requireProperty(...)`. The required accessor is `requireProperty`, not `require`. Read the focused property-access article for a typed configuration boundary and `TestFixture.withProperty(...)` scenarios.

Avoid reading environment variables deep inside domain code. Pass configuration into handlers or service boundaries where it can be tested.

For local development, use the Fluxzero dev server. It starts the local runtime and proxy, launches the production
Spring main class with the correct runtime ports/properties, and replaces it after source changes. Keep stable
environment choices in `.fluxzero/dev.yaml`; use the manual test-classpath runtime only as an explicit fallback.

When the app needs users, keep Fluxzero IDP settings under `fluxzero.auth.*` and use the authentication docs. Production deployments provide a real tenant, while local tests can import `FluxzeroIdpStub` and get test-support defaults.

The runtime exposes WebSocket endpoints for commands, queries, events, event sourcing, key-value, search, scheduling, and optional admin operations. Treat that as operational context; application code should use SDK APIs instead of building protocol clients by hand.

Runtime namespace defaults to `public` when no namespace is supplied and normalizes namespace values to lowercase. Use explicit namespaces only when the deployment model needs isolation.

Runtime health and readiness are different: `/health` means the process is up, while `/ready` includes availability/database readiness and should be used for deployment readiness checks.

The SDK uses ZSTD for default WebSocket compression and document serialization and requires a ZSTD-capable Runtime.
Document and legacy message encoding uses bounds-checked Java array operations. Existing MessagePack storage
and transport representations remain unchanged; applications need no migration or JVM-wide MessagePack property.
The upstream MessagePack library is used only as a test reference and is no longer a transitive runtime dependency.
Applications that directly use `org.msgpack` classes must declare `org.msgpack:msgpack-core` explicitly.

The SDK also reads historical LZ4 documents using bounds-checked Java compression and decompression, without Unsafe or
native LZ4. SDK connections advertise `Fluxzero-Supported-Document-Compression: ZSTD,LZ4,NONE`, independently of
outer WebSocket compression. A Runtime supporting this header preserves stored document bytes whenever the client
supports their codec and converts only unsupported formats. No bulk storage migration is needed. Explicit LZ4,
GZIP and NONE WebSocket configurations remain available. These compression defaults are not gated by
`fluxzero.defaults.version`.

## Controlled shutdown

`Fluxzero.close()` calls `Client.prepareShutdown()` before application cleanup and consumer drain. WebSocket clients
then suppress ingress-stall/recovery monitoring and stall-triggered closure, including existing and new namespace
clients, while preserving transport, pending results and other diagnostics. Direct lifecycle owners can call
`prepareShutdown()` before their own drain and `shutDown()` afterwards. Custom clients inherit a no-op preparation
hook and must keep resources usable until shutdown. This lifecycle is the same for Java and Kotlin.
