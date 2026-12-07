# Bounded application shutdown

Configure `fluxzero.shutdown.timeout` (`FLUXZERO_SHUTDOWN_TIMEOUT`) through the application's `PropertySource`.
It is an optional nonnegative ISO-8601 duration, resolved once at build time. `builder.shutdownTimeout(Duration)`
overrides it. With neither value set, `close()` uses the existing tracking and request waits. See [native handler
retirement](#native-teardown-without-a-drain-budget) for the teardown order. Zero forces immediate cleanup. Invalid values fail before using the client.

## Lifecycle owner

The configured route is shared by `Fluxzero.close()`, the SDK JVM hook and managed `FluxzeroSpringConfig` shutdown.
`shutdown()` returns an async `ShutdownOutcome`; without configuration it fails before changing lifecycle state.
Concurrent calls share one logical outcome and one deadline. Caller cancellation or blocking callbacks cannot cancel
or hold the application's shutdown completion.

Phases are `ACTIVE → DRAINING → CLOSING → CLOSED`. `shutdownStatus()` reads local phase and pending activity/tracker
counts without Runtime I/O. With no shutdown budget, both counters always read zero, including while work is running.
The phase is then the only lifecycle signal. The snapshot does not measure overall application health. A host can withdraw HTTP readiness
at DRAINING while leaving liveness healthy. HTTP routing and Runtime tracking have independent intake boundaries.

At DRAINING the SDK atomically fences new business batches, root local dispatch and registrations. It retains local
handlers, request correlation and transports for accepted work. `Client.prepareShutdown()` and destruction callbacks
start only at CLOSING after drain or deadline, so reconnect/recovery remains available while draining.

`COMPLETED` requires accepted processing and owned cleanup to finish. `FAILED` reports lifecycle/completion failure;
successfully publishing a business error is completed request processing. Failures of operations still pending at
the drain fence remain part of that outcome; fully settled historical operations do not affect a later shutdown. `TIMED_OUT` reports budget exhaustion and
begins forced SDK cleanup. Failure diagnostics contain exception class names only. Outcome snapshots can remain at
CLOSING while forced cleanup continues. No SDK `System.exit`/`halt`; the platform owns final process termination.

## Completion boundary

Accepted whole batches include the outer batch-interceptor stack, queued workers, returned async handler results,
SDK-registered writes, commits and result publication. Earlier batches with pending async results remain retained.
Local dispatch includes dispatch interceptors and response mapping. SDK lifecycle telemetry remains publishable
during cleanup. Use existing `message.captureContext()` for asynchronous local continuations; stale completed
contexts do not authorize new roots. Unregistered detached background work is outside the contract.

Incoming business intake and outgoing completion are different boundaries. Outgoing command/query/custom-topic
requests retain their request futures and reply correlation; fire-and-forget sends retain their selected dispatch
guarantee without awaiting remote business processing. Native HTTP has the same admission/completion boundary as
proxy-routed HTTP, including when an interrupted synchronous caller leaves its request pending. Local-server web
forwarding retains HTTP handling and the returned response-publication completion without changing normal batch waits.
Return or compose arbitrary external I/O and asynchronous SDK reads into the handler result; merely starting them
does not automatically register them with the drain.

Do not enable `awaitAsyncResults` or `awaitOutgoingWrites` merely to get shutdown completion. Their normal batching,
position and throughput semantics remain unchanged. Manual positions stay application-owned. Client-controlled
positions keep their existing guarantee/cursor behavior. There are no per-message shutdown acknowledgements,
position rewinds or automatic retries of external side effects. Owned terminal disconnects await `STORED` independently of the application's publishing default, including error
exit and forced abandonment. Each tracker releases after its own completion,
without waiting for the slowest unrelated tracker. Crash recovery still depends on existing positions and retention. Cancellation or max-index suspension initiated
before drain retains its existing policy; starting drain does not retroactively reserve already released work.

Full consumer detachment removes registry ownership without clearing the handler list retained by an accepted
batch. Partial handler deregistration on a continuing consumer keeps its existing policy. If SDK handler cancellation
returns before processing ends (bounded wait, interruption or self-cancel), automatic checkpoints are permanently
fenced for that tracker; interceptor cleanup follows actual termination. Forced timeout/abort fences owned tracker
checkpoints before publishing the outcome, including on an external transport that stays open. It also stops new
read cycles and independently requests terminal tracker release without waiting for abandoned callbacks. Final release
still runs at actual worker exit to settle reads admitted before the fence but registered after the early release.
This preserves an honest pending-work status and does not imply termination of user code or external I/O. Redelivery
can overlap abandoned effects; network/Runtime availability still determines remote takeover timing. Timely completed
batches keep normal checkpoints. A store already sent may finish. A retry waiting for backoff checks the fence
again before sending. Manual updates remain caller-owned. This does
not undo earlier acknowledgement allowed by `awaitAsyncResults=false`, promise async drain without a budget, or keep
all local dependencies alive after manual combined registration cancellation.

The SDK defers its own final disconnect; it does not renew the Runtime's optional `purgeDelay`. That timeout uses
processing age, including time already elapsed before drain. If it expires first, the Runtime can reclaim ownership
while local work still runs. An explicit disconnect updates the consumer cluster directly; periodic timeout checks
are a fallback rather than a required step or a guaranteed takeover deadline.

Low-level consumers can use `DefaultTracker.start(..., fluxzero)` without `DefaultTracking`. Pass both a custom
`TrackingClient` and the owning `Fluxzero` when using a custom transport. Its exact message type, topic and namespace
remain authoritative; the SDK does not replace or close that supplied transport. Application properties, context,
batch interceptors and tracker identities still apply. With a shutdown budget, the tracker joins intake fencing,
accepted-work drain and final disconnect. Without a budget, the application's client shutdown cancels it.

For an asynchronous batch callback, use `DefaultTracker.startAsync(batch -> completionStage, config, trackingClient,
fluxzero)`, or its message-type/topic overloads. The non-null returned stage represents the complete callback: the
tracker awaits it before position storage and the next batch, even with `awaitAsyncResults=false`. Failure stops the
tracker without storing that batch's position. Manual position and interceptor policies still apply. Compose all
processing into that stage and propagate message context explicitly when moving work to other threads.

Existing void callbacks retain their position policy. Register additional asynchronous completion through
`AsyncCompletionScope` when needed; the SDK cannot infer detached work. Client-only/TrackingClient-only overloads and
hand-written read loops do not automatically join application drain: a fetched batch does not prove processing or
position completion. Choose an explicit owner rather than relying on an ambient application or shared client. Internal
request-correlation trackers and cache fillers deliberately remain transport-owned so replies and cached continuation
traffic remain available, including lazy startup during business drain.

For a necessary in-process Runtime consumer, declare a **dedicated** consumer with
`ConsumerConfiguration.builder().shutdownContinuation(true)` or `@Consumer(shutdownContinuation = true)`; default is false.
It stays active while accepted work remains, then closes with the other trackers. Separate business intake by consumer
name and filters. Known conflicting roles for one consumer are rejected. The SDK cannot classify arbitrary handler
business semantics, so do not label a mixed business consumer as continuation-only. No new wire protocol or Runtime
drain acknowledgement is required.

Incomplete chunked input fails explicitly at drain, including a body registered concurrently with the transition.
It prevents a COMPLETED outcome. Complete bodies remain readable. Custom client, interceptor and registry completion
contracts must represent actual work; custom replacements that cannot support bounded shutdown must fail explicitly.

## Spring and reentrancy

`FluxzeroSpringConfig` drains its own managed instance on `ContextClosedEvent` before Spring destroys handlers and
dependencies, retains SDK resources through destruction callbacks and closes the instance at its existing ownership
point. Externally supplied instances remain externally owned. Bean destruction does not authorize new local business
dispatch. Spring uses its own shutdown hook; the SDK must not add a competing hook.

An external `DefaultFluxzero` owner's sequence is `prepareShutdown()` completion → Spring context destruction →
`close()`. `shutdown()` also closes SDK resources, so it is unsuitable before destruction callbacks that still need
those resources. Preparation and final close share the original total deadline. Keep combined registrations
alive until drain finishes; `Registration.cancel()` still stops tracking and unregisters local handlers without
providing application-wide completion. A managed bounded instance rejects an unobservable custom `SpringHandlerRegistry`
at startup.

From an accepted handler, request SDK shutdown without awaiting the outcome. `close()` is non-joining in accepted
work and owned lifecycle callbacks. Synchronously calling `context.close()` from the work being drained cannot
complete a drain and gives FAILED; Spring may continue destruction. Ask the **context lifecycle owner** to close
asynchronously outside the accepted request context, letting that handler return. SDK-only shutdown does not close
the Spring context or establish Spring bean-destruction ordering.

Registration and partial startup rollback release only resources acquired by that operation. SDK registrations roll back their acquired handles; custom registries must undo their own partial mutations
before throwing when they have not returned a registration handle. Multiple shutdown calls are idempotent and never renew the deadline.

## Native teardown without a drain budget

The default stop route preserves existing tracker, gateway and request-handler waits. It adds no application timeout,
completion counter or ACTIVE-dispatch guard. The lifecycle owner arms native local registries before cancellation:
local registration removal is deferred while tracking stops with its existing waits. Before Spring bean destruction,
the whole registry retires. Plain SDK close retains its old cleanup callbacks and all request graces before retirement.

Native registries preserve canonical matching under the current message/namespace context, including former class
registration and self-handler suppression. A subsequent lookup matching a retired non-passive local handler fails
before invocation, mirroring or remote fallback. Passive-only and genuine no-match dispatch keep their semantics.
All prepared/raw plans are invalidated; terminal negative selection must not bypass a retired first registry through
a later payload-first fallback. Already selected old invocations are not cancelled by this boundary.

Ordinary ACTIVE deregistration remains ordinary deregistration. External Spring instances are not globally retired by
a context that does not own them. An explicit registration owner can use `DefaultFluxzero.prepareHandlerTeardown` at
its stop boundary; do not substitute this operation for a configured application drain.

`HasLocalHandlers.prepareLocalHandlerTeardown()` and `retireLocalHandlers()` are terminal, idempotent provider hooks.
Providers must support concurrent calls to either hook: lifecycle ownership and lazy gateway enrollment can overlap.
Preparation rejects new native registrations, including factories that started before preparation but finish later.
Merged hooks and owner cancellation attempt every phase even after a throwable; the original first throwable is
preserved, including completion wrappers, with later failures suppressed when that throwable supports suppression.
Native, merged and SDK delegate registries participate; opaque custom registries default to their existing behavior and must
implement their own selection-preserving retirement. Never infer former intent from `canHandle()` or a registry-wide
"had handlers" flag, and do not blanket-block cleanup egress. Handler factories run outside registry locks. Native
retired delegates remain application-local references until the closed application is collected; bean/resource
destruction still occurs, and there is no global cache of retired handlers.

## Deployment acceptance

Use a direct Java entrypoint/exec-form command, for example `CMD ["java", "-jar", "/app.jar"]`; verify the JVM hook
with an actual platform stop. SIGKILL, OOM termination and process loss cannot drain. For Kubernetes, `preStop` precedes
the stop signal and spends the same pod grace budget. Budget for preStop + SDK drain + other cleanup + margin.
For ECS/Fargate, check the actual `stopTimeout` independently of target deregistration. Do not copy a timeout from an
example without checking the owning manifests. Do not mutate production settings as part of an SDK fix.

Full application readiness, partial-batch handoff and optional future Runtime lifecycle protocols require separate
contracts. Keep HA/recovery operational even when an instance cannot drain.

See [configuration](../configuration.md), [tracking](../tracking.md),
[advanced builder and request-close grace](advanced-builder.md) and [WebSocket recovery](websocket-recovery.md).
