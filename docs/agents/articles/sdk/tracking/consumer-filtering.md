# Consumer delivery filters and long reads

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
