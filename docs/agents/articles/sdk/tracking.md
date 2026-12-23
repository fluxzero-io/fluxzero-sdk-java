Use tracking guidance when a handler consumes messages asynchronously, needs an explicit consumer, or must replay history. Do not simulate tracking positions in application code.

`@Consumer` defines the logical stream position and tracker shape for a handler, class, or package:

- `name` is the durable consumer identity. Reusing it continues from the stored position.
- `threads` controls tracker concurrency for that consumer.
- `singleTracker = true` forces strict global ordering.
- `ignoreSegment = true` lets the consumer receive all segments; combine with `@RoutingKey` only when client-side filtering is intentional.
- `maxFetchBytes` caps serialized payload bytes per fetch.
- `awaitSendAndForgetFutures = true` waits for outgoing commands started during a batch before storing the consumer position.

```java
@Component
@Consumer(name = "order-projection", threads = 4)
class OrderProjection {
    @HandleEvent
    void on(CreateOrder event) {
        // Update a projection or publish follow-up work.
    }
}
```

Handlers without explicit consumer configuration use the unconfigured-handler fallback. `fluxzero.tracking.unconfiguredHandlerConsumerMode=perHandler` gives each handler class a generated default consumer. `defaultAppConsumer` shares the application default consumer. With `fluxzero.defaults.version >= 2026.05.20`, `perHandler` is the default.

When segment ownership changes, a waiting read or segment claim checks its newly assigned range for existing work.
It does not need a new publication or the idle deadline to resume. Do not add polling or dummy publications for this.

Start with the default `LoggingErrorHandler`: log failures and continue without retry, with monitoring and recovery
for skipped effects where needed. **`ThrowingErrorHandler` can stop the affected tracker until explicit restart,
even for functional rejection; it does not automatically retry or resume.** Unlimited retries are appropriate only
for recoverable failures with safely repeatable effects, acceptable blocked progress and lag alerts. Read
`/docs/sdk/tracking/error-policy` before changing the policy.

Replay is a code/configuration decision, not a casual runtime action:

```java
@Component
@Consumer(name = "rebuild-orders-v2", minIndex = 0)
class OrderRebuilder {
    @HandleDocument
    OrderDocument on(OrderDocument document) {
        return document;
    }
}
```

Use a new consumer name plus `minIndex = 0` for a full replay. Use `maxIndexExclusive` for a bounded correction window. Convert time windows with `IndexUtils.indexFromTimestamp(...)` when the source period is known.

Before adding replay logic, inspect the handler side effects:

- Projection/document rebuilds are usually safe.
- External writes, payments, emails, and business-impacting commands need idempotency or user confirmation.
- A live replay can run in a separate consumer while the original consumer continues, but only when duplicate effects are safe.

For document rebuilding after search or upcaster changes, increment `@Revision` on the document type and return the document from a new `@HandleDocument` replay consumer so the store writes the current representation.

For monotonic identifiers, model the sequence as a query backed by persisted counter state. Use `@Consumer(singleTracker = true)` only for a global sequence; omit it when routing keys partition independent counters naturally.

Use `Tracker.current()` for the original fetched batch during processing, including batch interceptor cleanup.
Between batches, a flow regulator or tracking client sees the tracker identity with a null `messageBatch`.
A snapshot captured during processing keeps its own batch reference for as long as that snapshot is held.

Canceling a tracking registration lets an active batch finish before requesting release of its segment ownership
with a `DisconnectTracker` using `STORED` delivery. This also applies when other consumers keep the client connected. Cancellation from
inside a handler releases ownership only after the processing stack has returned. A Runtime handover is not an
exactly-once guarantee after a crash; retain the usual replay-safe handling of external side effects.

Closing the client gives outstanding terminal releases a bounded grace period before closing the transport.
The caching wrapper and WebSocket tracking client each wait at most two seconds; an already completed release
adds no wait. Admitted result callbacks receive at most one additional second. Other WebSocket clients allow
one second for already-issued commands, without waiting for long polls. These are per-component budgets and
can accumulate during full application shutdown. A disconnected Runtime or a timeout still requires the usual
replay-safe recovery; closing from a result callback does not wait on that callback itself.

## Controlled shutdown

Canceling a tracking registration stops fetching new batches and waits at most one second for its tracker threads,
sharing that budget across parallel trackers. Active batches are not interrupted. When handler tracking is stopped,
in-flight callbacks retain their handlers; partial unregistration from a running consumer retains its existing behavior.
If cancellation returns with handler processing unfinished, its entire uncertain batch remains eligible for replay,
even if a later error-handler retry returns normally. Already executed effects may therefore repeat. A checkpoint
already started after completed processing may still finish. Direct DefaultTracker/proxy callbacks retain their own
completion policy, and `awaitAsyncResults=false` still permits acknowledgement before returned futures complete.
Interceptor cleanup follows worker exit. Custom cleanup must itself be bounded; this is not a global shutdown deadline.
A handler that cancels its own registration, also from an `ASYNC` worker, is the exception: when it was the consumer's
last registration, its active batch finishes with all handlers and stores its position. The batch stays eligible for
replay if the consumer still tracks other topics. Unfinished batches of its other tracker threads, and a batch whose
handler closes tracking, are also replayed.
If another registration still tracks the same topic, the consumer continues without the cancelled handler, which misses
the rest of the active batch. If the consumer also stops during that batch, from any thread, the whole batch stays
eligible for replay even when it finishes within the wait. Cancelling separate registrations of one consumer together
therefore repeats an active batch; one `registerHandlers` call with all handlers has one registration and avoids this.

An active batch requests release of its segment ownership after finishing
with a `DisconnectTracker` using `STORED` delivery. This also applies when other consumers keep the client connected. Cancellation from
inside a handler releases ownership only after the processing stack has returned. A Runtime handover is not an
exactly-once guarantee after a crash; retain the usual replay-safe handling of external side effects.
