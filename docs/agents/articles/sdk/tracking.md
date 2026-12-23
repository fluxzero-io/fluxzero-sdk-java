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

- Projection/document rebuilds are usually safe.
- External writes, payments, emails, and business-impacting commands need idempotency or user confirmation.
- A live replay can run in a separate consumer while the original consumer continues, but only when duplicate effects are safe.

For document rebuilding after search or upcaster changes, increment `@Revision` on the document type and return the document from a new `@HandleDocument` replay consumer so the store writes the current representation.

For monotonic identifiers, model the sequence as a query backed by persisted counter state. Use `@Consumer(singleTracker = true)` only for a global sequence; omit it when routing keys partition independent counters naturally.

Use `Tracker.current()` for the original fetched batch during processing, including batch interceptor cleanup.
Between batches, a flow regulator or tracking client sees the tracker identity with a null `messageBatch`.
A snapshot captured during processing keeps its own batch reference for as long as that snapshot is held.

Canceling a tracking registration stops fetching new batches and waits at most one second for its tracker threads,
sharing that budget across parallel trackers. Active batches are not interrupted. Closing the Fluxzero instance
instead gives all consumers together the budget of `fluxzero.shutdown.trackingTimeoutMillis` (default 10000). When handler tracking is stopped,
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

Closing the client gives outstanding terminal releases a bounded grace period before closing the transport.
The caching wrapper and WebSocket tracking client each wait at most two seconds; an already completed release
adds no wait. Admitted result callbacks receive at most one additional second. Other WebSocket clients allow
one second for already-issued commands, without waiting for long polls. These are per-component budgets and
can accumulate during full application shutdown. A disconnected Runtime or a timeout still requires the usual
replay-safe recovery; closing from a result callback does not wait on that callback itself.

## Consumer delivery filters and long reads

`fluxzero.tracking.consumerFiltering` (`FLUXZERO_TRACKING_CONSUMER_FILTERING`) enables conservative server filtering
from the actual registered handlers. `fluxzero.tracking.maxWaitDuration` (`FLUXZERO_TRACKING_MAX_WAIT_DURATION`)
accepts ISO-8601 durations such as `PT15M`. Filtering and a fifteen-minute idle wait are automatic on supporting
peers, independently of `fluxzero.defaults.version`. Set filtering to `false` to disable or the wait to `PT1M` for
sixty seconds. Explicit properties override either default;
per-consumer `ConsumerConfiguration` builder values and explicit `@Consumer(maxWaitDuration = ...)` seconds win over
the wait property. Omitted annotation values inherit. Resolve from the owning application's property source.

A waiting read or segment claim must resume when a rebalance assigns it work, including when another tracker joins
during an active claim. Existing messages in the newly assigned range need no additional publication or idle timeout.
Do not add application polling or dummy publications to trigger delivery after a rebalance.

Payload selection is derived per handler method from the active resolver chain and `allowedClasses`, then unioned
per effective consumer. Known bean and trigger resolvers only constrain their annotated parameters; an extra
`JsonNode` view does not widen a separate typed payload parameter. Final classes can supply
exact names. Open and sealed supertypes remain broad until a complete subtype catalog exists: reflection may omit
unloadable permitted subclasses, so enumerating the currently visible sealed leaves is insufficient. This includes
`non-sealed` branches and constant-specific enum subclasses. Final `@TrackSelf` payloads provide their mandatory type
boundary even for methods without a payload parameter; web self-handlers retain route matching and automatic OPTIONS.
Automatic Model command handlers expose their actual payload matcher boundary, for both command-owned and
Model-owned `@Apply` methods. Scheduled commands select the `ScheduledCommand` envelope on SCHEDULE, then apply
ordinary COMMAND selection after relay; do not narrow the relay by locally registered inner command types.
Local automatic handling issues no server Read. These rules apply equally to Java and Kotlin.
Unknown batch interceptors can transform serialized inputs and therefore widen admission. Built-in selection-preserving
interceptors keep filtering. Wrap observational lambdas with `BatchInterceptor.preservingConsumerFilter(interceptor)`
only when omitting rejected inputs is safe and the interceptor cannot turn one into a handled message. Alternatively
provide a complete `describeConsumerFilter(downstream)` input projection. Composition preserves actual order, after
serializer projection. Sync fixtures use the same admission rules; async fixtures execute batch transformations.
Caster registration batches are atomic on conflicts. All filter-refresh listeners are attempted even when one fails;
registration/cancellation still reports activation errors, with later errors suppressed. Do not ignore those errors.
Hand-written reads without a blueprint retain broad delivery, including after a filtered read on the same tracker;
`readFromIndex` is a direct log read. Explicit traditional filters/cursors remain. The unspecified SDK idle wait is
now fifteen minutes on capable peers and sixty seconds on old/off peers; choose an explicit wait when required.
All persistent legacy aggregate roots require `@Aggregate`; unannotated loads or newly created roots fail.
Implicit legacy aggregate-value arguments require `@Aggregate` on their declared type, including inherited markers.
Such an argument does not constrain payload selection; another required payload argument or `allowedClasses` can.
An unannotated bare value is a payload argument. Runtime does not inspect aggregate metadata for filtering.
Payload/revision facts include upcaster inputs and aliases, conservatively widened for dynamic transformations,
custom extensions, arrays and open supertypes. Web filters reuse compiled route patterns and automatic HEAD/OPTIONS.
Web selection uses the actual composed package/class/method/property paths, absolute origins and automatic
HEAD/OPTIONS, including static mount/fallback routes. Shared automatic OpenAPI, API-reference and static routes
remain eligible for all declaring consumers while invocation retains one owner. This also preserves sync-fixture
admission when local and tracked registration orders differ. Socket consumers preserve known HTTP and handshake paths;
session-correlated websocket replies, pongs and cleanup remain eligible on unmatched paths where session lookup can
handle them. This only widens the necessary websocket methods. Websocket methods do not imply automatic OPTIONS.
Methods with multiple message annotations retain their payload selection for each message type.
Unknown metadata/formats remain eligible. Standard document/interceptor wrappers preserve selection; subclasses
that can widen invocation remain unrestricted unless they explicitly supply conservative metadata. Standard Stateful
handlers contribute the union of their own and recursively discovered member payload types, including static creation
handlers. Parent/member context injection is not a payload requirement. Associations still resolve instances on the
client; a matching type can arrive without an associated instance. Unknown/custom matching and open payload types
remain broad. Stateful web handlers retain broad selection; HTTP body types are not wire payload types.
Graph-change expansion preserves a proven delegate payload boundary
(e.g. `allowedClasses`); graph-only handlers remain broad. Runtime uses the Common implementation; Test Server/local tracking match.
`SerializedMessage.route` is optional and independent of body `Data.type`. Web producers project method + space +
origin/raw path after their final serialized interceptors, including proxy chunks and socket frames. Query and fragment
are excluded; encoded separators, plus signs and Unicode are not decoded. Runtime filtering never reads metadata or
body bytes. Missing routes stay eligible, while null body type does not widen a known route. Low-level Java/Kotlin
publishers can call `WebRequestRoute.update(message)` after changing final request metadata.
`Fluxzero-Message-Envelope-Version: 2` independently negotiates native routed envelopes. Older peers receive ordinary
JSON/CBOR (CBOR fallback for BINARY); route-absent native messages stay byte-compatible v1. Old stored inputs remain
eligible without deriving routes from metadata. SDK protocol readers accept both envelope versions.
Runtime storage writers default to native v1 (routes omitted). Upgrade all storage readers before setting
`fluxzero.runtime.messageEnvelopeVersion=2` / `FLUXZERO_RUNTIME_MESSAGE_ENVELOPE_VERSION=2` and restarting writers.
Before activation, type filtering works and absent stored routes remain broadly eligible. Switching back to `1` does
not rewrite existing v2 data. For a filtering incident, deploy Runtime with `fluxzero.runtime.consumerFiltering=false`
(`FLUXZERO_RUNTIME_CONSUMER_FILTERING=false`, default `true`) while retaining its v2 reader. Reconnecting SDK clients
fall back to broad delivery and the compatibility wait; Runtime also ignores supplied blueprint filters. Existing
type/target/segment constraints remain. Stored data is untouched and older clients get compatible responses on the fly.
No offline migration is needed for this rollback; ordinary handover/reconnect latency remains. The offline route
downcaster is only needed to return to an unpatched binary without v2 read support. Disabling filtering does not rewind
positions already advanced by a faulty filter; recover those with an explicit affected-consumer replay/reset.
Standard SDK tracking connections advertise `Fluxzero-Mixed-Tracking-Results: 1`. On BINARY sessions a supporting
Runtime can encode reads mixed with acknowledgements or segment claims in one ordered response. Other mixed
batches and peers without this capability keep the previous encoding. This capability is independent of route
and filter support and leaves requests and position guarantees unchanged.

Runtime and Test Server advertise `Fluxzero-Consumer-Filter-Versions: 2` by default in the existing websocket handshake.
The SDK adapts every send/replay to the actual selected session. Missing/unknown capabilities strip the filter,
keep metadata-only refreshes local and fall back to the historic scan wait for SDK-selected long waits; explicit
builder waits retain their historical semantics. New runtimes accept old clients. Upcasting remains
application-side. Filters are delivery optimization, never authorization.

Full snapshots travel on first/changed reads, small references thereafter. Read telemetry retains request correlation
and carries only the reference. Cache misses recover before claims or
scans without cursor movement. Registration refreshes open reads before it returns; it does not replay previously
skipped messages. Subscriptions are application-instance scoped. Filtered consumers bypass broad SDK prefetch caches on supporting peers; legacy peers retain their configured shared cache.
A prefetch already started against legacy peers retains its normal lifecycle until client close, preserving cache
continuity for unfiltered consumers and downgrades. Fresh supporting connections do not start that broad prefetch.
Long reads preserve immediate relevant wakeup, independent transport liveness and cancellation. SDK-selected long
waits keep the previous sixty-second scan-yield boundary under irrelevant traffic. No stored-data migration is needed.

Synchronous TestFixture applies the same consumer selection before tracked handler execution, including automatic
Model and `@TrackSelf` handlers. Original serialized inputs retain their pre-upcast type/revision. True local handlers
bypass selection; registration and caster changes refresh the consumer union. The same filtering off-switch applies.
This validates admission while retaining synchronous dispatch semantics. Use async coverage for serialized dispatch
interceptors, batching and consumer lifecycle; use connected tests for protocol negotiation.

Asynchronous TestFixture completion follows the conservative handler selection for all peers: inputs excluded by a
consumer's blueprint do not keep that consumer pending, including when an older peer still delivers them broadly.
Set `fluxzero.tracking.consumerFiltering=false` when a test also needs to await batch interceptors for handler-irrelevant
inputs. Disabling filtering retains the previous batch-acknowledgement wait. Pending selection uses the original
serialized envelope and owning namespace, including schedules registered before their consumer.

A failed filter refresh still notifies all remaining consumers and peers, then reports the original failure. Local
registration may already be active; this is not atomic remote activation. Recover the affected tracking lifecycle
before relying on it. Filtering can delay a stalling interceptor reaching its desired size, within its existing
maximum stalling duration.
