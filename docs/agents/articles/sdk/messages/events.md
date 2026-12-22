Events are for asynchronous reactions. Model events normally carry the applied command payload,
so avoid inventing duplicate past-tense event classes unless there is a separate external fact.

## Model state and event boundaries

Directly addressed Models and their parents or further ancestors can be injected as `T` or `Graph<T>`.
For events/notifications with Model-commit metadata, Fluxzero uses that event's exact historical state and relations.
Use `@Association("property")` for a different payload/metadata ID or a qualified ancestor path;
`excludeMetadata = true` excludes metadata lookup; payload IDs and reachable Graph ancestors remain usable.
An empty `Graph<T>` can represent logical deletion; a non-null `T`
requires a present value: without it an event, notification or schedule handler is skipped and a request handler
answers `ModelErrors.notFound()` (`NOT_FOUND_EXCEPTION`, or a `NotFoundException` when `fluxzero.errors.notFoundException` is enabled; `ModelErrors.missingId(type)`, a `ValidationException`, when the request
carries no ID, also for a Model received by that payload's `@Apply` or rule method); `@Nullable` receives `null`. An ordinary event without a Model boundary resolves
directly addressed Models at one current pinned boundary; an event handled locally before it is stored has no index to
pin and reads current state.

Other handler kinds can resolve these parameters when the payload or metadata addresses a Model, using their
coherent handler load context. Document-authoritative values remain current-only document reads; they are not an
implicit historical document snapshot. Prefer direct `T` for a value and `Graph<T>` for navigation/history; injected
Graph reads retain the scoped conflict dependencies documented under `/docs/sdk/deep-dives/concurrent-commands`.

## Reactions and other streams

Use `@HandleEvent` for side effects, projections, notifications, and follow-up commands. Add a named `@Consumer` when the handler needs its own tracking and retry stream.

Do not put side effects in `@Apply`. Apply methods must be replayable. If an update should trigger email, metrics, or a secondary document, apply the state first and react from an event handler.

`Fluxzero.publishEvent(...)` is for explicit side effects and projections. It does not mutate Model state; apply an update for a persisted state transition.

New events published while handling `COMMAND`, `QUERY`, `WEBREQUEST` or `CUSTOM` inherit only the request's
application metadata (keys without the reserved `$` prefix) and the user entry of the configured `UserProvider`.
Explicit outgoing values always take precedence. No other `$` entry is inherited, including Model and aggregate
identity, chunk, schedule, request-timeout and custom `$` keys; use an unprefixed key for application context that
must reach the event. `$traceId` and `$trace.*` arrive through standard correlation data, as for every message type.
The incoming message is unchanged.

Use the specialized handlers when the stream is not a normal Model event:

- `@HandleNotification` reacts to published notifications.
- `@HandleDocument` reacts to search/document collection updates, usually from a stateful projection or document store.
- `@HandleError` reacts to handler errors; inject the failed payload with `@Trigger` when retry, compensation, or a correction needs the original command/query/event. Read error corrections for trigger filters, idempotency, replay, and an asynchronous fixture recipe.

When testing error handlers, document handlers, or other asynchronous consumers, use `TestFixture.createAsync(...)` so tracking behavior is exercised.

Model commits retain ordered per-Model event memberships. Store-only updates remain in that history but are not published to ordinary event consumers.

## Delivery defaults and completion

`Guarantee.DEFAULT` applies to publication, results/HTTP responses, WebSocket messages/ping/close, indexing,
document deletion/movement, collection deletion, audit trails, key-value writes, schedules, retention, and truncation.
SDK 2.x resolves it to `STORED`; SDK 1.x normally resolves it to `NONE`, while schedule-client creation and cancellation retain `SENT` without an override. This choice is independent of
`fluxzero.defaults.version`. Configure `fluxzero.publishing.defaultGuarantee`
(`FLUXZERO_PUBLISHING_DEFAULT_GUARANTEE`) as `NONE`, `SENT`, or `STORED` to override it. Despite its historic
property name, this setting applies beyond publication. The standard builder resolves its own property source
before creating components, including namespace views and TestFixture components. Direct WebSocket client calls use
that client's `ClientConfig.fromProperties(source)` policy, independent of application gateway configuration.
Metrics retain `NONE`. Ordinary bulk execution and explicit storage `AndWait` operations use `STORED` independently
of the configured default; result publication follows the configured delivery default. Internal model/aggregate/stateful-handler persistence keeps explicit durable guarantees.
Explicit concrete guarantees remain unchanged. `DEFAULT` is an SDK choice, never a wire value.

Remote request/reply publication uses the same `fluxzero.publishing.defaultGuarantee`
(`FLUXZERO_PUBLISHING_DEFAULT_GUARANTEE`). Without an override, SDK 2.x uses `STORED` and SDK 1.x retains
`SENT` for requests. An explicit `NONE`, `SENT`, or `STORED` applies to requests as well as other outgoing
operations, independently of `fluxzero.defaults.version`. The builder resolves the owning application's source
once, including namespace and lazy custom gateways. Direct `DefaultGenericGateway` construction keeps the same
major-version request default; `withDefaultGuarantee(...)` configures both publication paths.

For a per-call override, use `send(payload, metadata, guarantee)` or
`sendAndWait(payload, metadata, guarantee)` on a command/query gateway. The corresponding static methods are
`Fluxzero.sendCommand`, `sendCommandAndWait`, `query`, and `queryAndWait`. Typed `Request<R>` payloads retain
result-type inference. Pass `Metadata.empty()` when no metadata is needed.

```java
Fluxzero.sendCommand(command, Metadata.empty(), Guarantee.SENT);
Fluxzero.queryAndWait(query, Metadata.empty(), Guarantee.STORED);
```

```kotlin
Fluxzero.sendCommand(command, Metadata.empty(), Guarantee.SENT)
Fluxzero.queryAndWait(query, Metadata.empty(), Guarantee.STORED)
```

`DEFAULT` follows this shared property and the major-version request fallback when unconfigured.
Existing calls without a guarantee use the same policy. `NONE`, `SENT`, or `STORED` overrides only this invocation.
Batch callers can use `gateway.sendForMessages(guarantee, messages...)`; `GenericGateway` also accepts
`sendForMessage(message, timeout, guarantee)`. Neither override adds delay to form larger batches nor forces
locally handled requests through the Runtime. Custom gateway implementations retain their existing behavior for
`DEFAULT`; they must implement explicit guarantees to support `NONE`/`SENT`/`STORED`, otherwise these fail explicitly.

Even with `NONE`, request/reply futures still complete on the business response; publication acknowledgment
is a separate boundary. `sendAndWait()` waits for that response as well. With `STORED`,
the outgoing-write batch barrier does await storage before advancing the input position. This stronger boundary
can reduce throughput in short request chains; qualify the application when choosing a guarantee. A failure reported
by the publication future fails pending response futures and removes correlation callbacks.
With `NONE`, transport may return before an asynchronous failure, leaving the request to its normal response timeout.
Transport retries do not add a
business-level retry or an exactly-once guarantee across Runtime replacement.

Convenience calls return after dispatch/local handling, without waiting for each remote storage acknowledgement.
The default consumer's `awaitOutgoingWrites=true` waits for registered outgoing-command futures before committing
its position. A finished handler, a stored outgoing message, and a committed input position are separate boundaries.
This is at-least-once processing: a crash after publication but before position commit can repeat side effects;
use idempotent consumers. Storage acknowledgement does not mean that a downstream handler finished.

Outgoing commands within a batch can overlap their acknowledgements; independent trackers can keep processing while
another awaits storage. A tracker drains its own batch before claiming the next one, preserving segment ownership
and bounding pending completion state to the batch. Delayed acknowledgements apply backpressure there. Failed or
cancelled delivery prevents that batch's position from advancing, subject to the configured consumer error policy.
Transport retry/reconnect behaviour is unchanged. Shutdown cannot make an unacknowledged publication durable;
an uncommitted input remains replayable.

With asynchronous handling, the completion scope includes the framework-managed handler invocation. If
`awaitAsyncResults=false`, work started only by a later continuation of an unawaited returned stage is outside that
boundary. Incomplete streamed messages and invocations queued behind them retain deferred completion, because their bodies
may require later input batches; they cannot hold the current chunk position until the whole stream finishes.
Arbitrary application-created background work is also outside the tracked scope. Setting
`awaitOutgoingWrites=false` deliberately opts out of the outgoing-command barrier.

Outside tracking there is no consumer-position barrier. To observe acknowledgement or asynchronous failure,
keep the returned future:

```java
CompletableFuture<Void> delivery = Fluxzero.get().eventGateway()
        .publish(new Message(event), Guarantee.DEFAULT);
delivery.join(); // Wait at an explicit application boundary, not once per event in a handler.
```

```kotlin
val delivery = Fluxzero.get().eventGateway().publish(Message(event), Guarantee.DEFAULT)
delivery.join()
```

Locally handled or suppressed messages retain their existing local behaviour; `STORED` does not force a local-only
message into the Runtime. Request/response calls keep their response-completion contract. Metrics/transport diagnostics, internal durable persistence and position-store operations retain their explicit
guarantees. Low-level WebSocket client methods resolve DEFAULT from their client configuration; raw protocol
request objects require concrete guarantees.

In 2.x, `KeyValueStore.store(...)` and `delete(...)` return `CompletableFuture<Void>`, and
`storeIfAbsent(...)` returns `CompletableFuture<Boolean>`. Compose or await these futures when subsequent work
depends on the write; Kotlin callers can likewise use `.join()` when deliberate blocking is required.
Custom KeyValueStore implementations must implement these return types and `delete(key, guarantee)`.
Data protection explicitly awaits STORED writes before publishing references to protected values.
