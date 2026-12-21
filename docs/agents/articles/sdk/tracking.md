Use tracking guidance when a handler consumes messages asynchronously, needs an explicit consumer, or must replay history. Do not simulate tracking positions in application code.

`@Consumer` defines the logical stream position and tracker shape for a handler, class, or package:

- `name` is the durable consumer identity. Reusing it continues from the stored position.
- `threads` controls tracker concurrency for that consumer.
- `singleTracker = true` forces strict global ordering.
- `ignoreSegment = true` lets the consumer receive all segments; combine with `@RoutingKey` only when client-side filtering is intentional.
- `maxFetchBytes` caps serialized payload bytes per fetch.
- `awaitOutgoingWrites = true` waits for outgoing commands started during a batch before storing the consumer position.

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

Handlers without explicit consumer configuration use the unconfigured-handler fallback. Set
`fluxzero.tracking.unconfiguredHandlerConsumerMode` (`FLUXZERO_TRACKING_UNCONFIGURED_HANDLER_CONSUMER_MODE`) explicitly
to `perHandler`, `perPackage`, or `defaultAppConsumer`. Otherwise `fluxzero.defaults.version` chooses:
missing/before `2026.05.20` → shared application consumer; `2026.05.20` through `2026.07.26` → per handler;
`2026.07.27` or newer → per exact package and message type. Absolute HTTP test stubs use these same rules;
give a stub its own test consumer when it represents an independently running external service.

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
At the upper bound, batch interceptors finish before the tracker waits for a position reset.

Before adding replay logic, inspect the handler side effects:

- A mutable view needs the current-state writer from `/docs/sdk/search/current-projections`; a stable ID alone does not prevent stale overwrites.
- External writes, payments, emails, and business-impacting commands need idempotency or user confirmation.
- A live replay can run in a separate consumer while the original consumer continues, but only when duplicate effects are safe.

For document rebuilding after search or upcaster changes, increment `@Revision` on the document type and return the document from a new `@HandleDocument` replay consumer so the store writes the current representation.

Use typed identifiers from `/docs/sdk/manuals/ids`. A query is read-only; do not hide counter mutation behind an ID query.

## Consumer delivery filters and long reads

The SDK derives filtering from registered handlers and serializers. Keep it enabled; application code does not
need custom polling or type filters for ordinary typed handlers. Read `/docs/sdk/tracking/consumer-filtering` only
when extending interceptors/serializers, changing consumer filtering, or diagnosing missing delivery.

## Shutdown and registration lifecycle

Stopping a registration and closing an application have different drain boundaries. Effects in an unfinished
batch may repeat. `/docs/sdk/tracking/lifecycle` describes cancellation, handover and shutdown completion.
