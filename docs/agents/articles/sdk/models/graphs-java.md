# Model relationships and lazy Graphs (Java)

For a rule that guards a Model and all its known descendants, use
[`@AssertLegal(cascade = true)`](actions-java.md#guard-a-model-and-its-descendants). For example, closing a Project
can block changes to its Tasks and their children. `@Parent(validateAncestors = false)` cuts one inheritance route;
per-action exceptions belong on `@Apply(ancestorValidation = AncestorValidation.DISABLED)`.

## Relationships

A web handler can return a `Graph<T>` directly or as a `WebResponse` payload. The transported response contains
the composed JSON, including selected child paths and `@GraphProperty` values, not a live Graph. SDK callers use
`response.getPayloadAs(JsonNode.class)`.
Enable `@FilterContent` explicitly for viewer-specific filtering; ordinary typed responses remain typed.

Choose which relationships belong in the Graph first, then choose the deletion policy for each relationship.
A meaningful Graph relation without ownership is a normal use of `@Parent`, not an exception to the model.

| Intent | Modeling |
| --- | --- |
| Store an ID without registering a Graph relation | A plain typed ID, without `@Parent` |
| Register a Graph relation with cascade deletion | `@Parent` (the default `deleteOnParentDeletion = true`) |
| Register a Graph relation without cascade deletion | `@Parent(deleteOnParentDeletion = false)` |

A typed ID alone does not create a Graph edge. Adding `@Parent` makes the relation available to Graph navigation;
`pathInParent` separately chooses whether to include it at a named document/serialization path.

For example, one Model can have two parents with different meanings:

```java
@Model
record LineItem(
        @EntityId LineItemId lineItemId,
        @Parent(pathInParent = "lines") OrderId orderId,
        @Parent(deleteOnParentDeletion = false) ProductId productId,
        int quantity) {
}
```

Here `LineItemId`, `OrderId` and `ProductId` are typed `Id<T>` values for their respective Models.
The same line belongs to its order and has a non-owning Graph relation to its product. Deleting the order cascades
to the line; deleting the product does not. Both relations support typed Graph navigation. The product edge has no
`pathInParent`, so it is not automatically included in a product's composed document. Leave off `@Parent` on
`productId` instead when only the reference value is needed, without Graph navigation.

Deleting the non-owning Product removes the active Graph edge but does not rewrite the surviving LineItem's
`productId` field. A current Graph no longer exposes that parent. Record a replacement or cleared reference with an
explicit domain action when required. Deleting Order removes LineItem, never Product through that child relation.

`deleteOnParentDeletion = false` does **not** prevent the referenced Model from being deleted. Use
`preventParentDeletion = true` when a surviving child must reject logical deletion. `@Parent` is not an unrestricted foreign-key
annotation: concrete cycles between Model IDs are rejected, including cycles containing non-owning edges.

### Parent validation shorthands

```java
@Model
record LineItem(
        @EntityId LineItemId lineItemId,
        @Parent(required = true, maxChildren = 100, preventParentDeletion = true)
        OrderId orderId) {}
```

- `required = true` requires a non-empty reference and every referenced parent to exist in the final commit state.
  Parent and child may be created together. For a collection-valued reference, empty means missing.
- `maxChildren = n` limits distinct children per parent ID, logical child Model type and composition path. `-1` is
  unlimited, zero forbids growth and values below `-1` are invalid. Existing overcapacity may stay unchanged or shrink.
- `preventParentDeletion = true` blocks logical parent deletion while the relation survives and disables cascade on
  that edge. Moving or deleting the child in the same commit releases the parent; detaching does too when the final
  reference still satisfies `required`. Physical erasure is outside this domain check.

These options are SDK shorthands, not persisted Runtime constraints. The SDK records their Model and relationship
reads in the ordinary commit readset, so concurrent attach, move or deletion conflicts and RETRY reevaluates the
check. All enforcing writers must use a supporting SDK and include the child contract in the generated Model index.
Use an explicit Graph assertion for custom errors or richer state-dependent rules. For exact TestFixture failures,
use `ModelErrors.parentRequired`, `parentNotFound`, `maxChildrenExceeded`, or `parentDeletionBlocked`.

Use `@Parent` on the child:

```java
@Model
public record Task(
        @EntityId TaskId taskId,
        @Parent(pathInParent = "tasks") ProjectId projectId,
        TaskDetails details,
        boolean completed) {
}
```

The child remains an independent Model with its own lifecycle boundary. This task's `@Parent` expresses both a
Graph relation and cascade ownership. Being displayed below or deleted with the parent does not make it a `@Member`.

- Updating `projectId` moves the task.
- The parent and siblings do not need to load for a task-only change unless applicable cascading assertions need parent state.
- Typed `Id<Parent>` supplies the relation type. A role is only needed for untyped/ambiguous IDs.
- For one polymorphic typed relation, use `@Parent(types = {Project.class, Folder.class}, ...) Id<?> parentId`; the
  concrete typed ID selects one statically declared parent type. Use separate properties for distinct relation roles.
  The standard serializer writes `{"name":"project","id":"owner-a"}` for such a property (using the actual logical
  Model name). Each allowed Model declares its concrete ID class as `@EntityId`; `types` is also the read allowlist.
  No additional `@JsonTypeInfo` is needed. Unknown, ambiguous or conflicting names fail rather than guessing.
  Custom concrete ID deserializers retain the enclosing property context.
- `pathInParent` is a stable public graph-placement and serialization contract. A pathless relation remains available through
  typed `Graph` traversal and parent-deletion lifecycle handling, but is not emitted as a named JSON graph edge.
- A child is logically deleted by default when any parent referenced by that `@Parent` is finally deleted. Set
  `deleteOnParentDeletion = false` for a non-owning relation, including shared or independently retained children.
  A physical `DESCENDANTS` [deletion plan](migration.md#deletion) ignores this policy and selects such a child too.
- Relationships are temporal; graph reconstruction can pin a `stateIndex`.
- Same-type recursion is supported. A `Folder` may hold
  `@Parent(pathInParent = "folders") FolderId parentFolderId`; Fluxzero accepts an arbitrarily deep tree and atomically rejects
  a concrete cycle. This remains a relation between independent Models, not an embedded recursive object.

Inject parents and further ancestors into assertions, interceptors and applies:

```java
@AssertLegal
void assertOpen(
        Task task,
        @Association("tasks") Project parent,
        Portfolio grandparent) {
    // Read-only ancestor dependencies.
}
```

Use `@Association` when the relation/path or same-type target would otherwise be ambiguous.

Every root and descendant in a materialized Graph retains its own serialized type and `@Revision`. The ordinary
serializer upcasts nodes independently and lazily; do not create a Graph-wide upcaster. Use
`@HandleDocument` and return the complete Graph only when evolved node JSON must be persisted
back into the derived projection. That operation must preserve the root, state boundary, nodes and placements and does
not modify direct Models, histories or relationships.

### Several parents in one relation

Use a collection when one relation can refer to several parents. Each distinct ID creates an ordinary Graph edge
with the same path and policies. Null or empty collections create no edges; null elements, raw or nested collections,
arrays and maps are rejected. List order does not define Graph child ordering. Typed IDs supply the element's Model
type; untyped IDs can use `@Parent(ParentModel.class)`, and polymorphic ID elements can use `types`.

```java
@Model
public record SharedDocument(
        @EntityId DocumentId documentId,
        @Parent(pathInParent = "documents", deleteOnParentDeletion = false)
        Set<ProjectId> projectIds) {}
```

Adding or removing IDs changes those edges atomically. Graph reads retain the usual relationship conflict checks.
A singular parent lookup must still be unambiguous; use plural navigation to inspect several parents. With cascade
enabled, deleting **any** owning parent deletes the child, even if other parents remain. Parent-scoped identity still
requires one unambiguous scope. Schedules and cascading assertions use every declared parent ID as well.


## Loading and event parameters

`loadModel`, `loadGraph`, `loadCurrentGraph` and coherent `loadModels` default to functional-ID conversion:
construct the model's typed ID where needed and apply `@EntityId` affixes. Their `applyAffixes=false` overloads
use the supplied `toString()` unchanged, including any prefix already present on a typed ID. Both modes try the
primary identity first and retain alias resolution; they never guess whether a string already includes affixes.
For a full parent-scoped key use the false overload; parent-argument overloads still accept functional child IDs.
Untyped lookups already use literal strings. Historical repository Graph reads and verified `loadCurrentModelState`
retain their separate exact-identity contracts. `graph.current()` retains exact identity and owning repository,
without alias redirection. Neither the option nor current reads change the active mutation's snapshot/readset.

```java
Graph<Project> current = Fluxzero.loadCurrentGraph(graph.id(), Project.class, false);
```

```java
Project project = Fluxzero.loadModel(projectId).get();

Graph<Project> graph = Fluxzero.loadGraph(projectId);
Project sameProject = graph.get();
String publicId = graph.functionalId();
List<Task> tasks = graph.childModels("tasks", Task.class);
Graph<Project> previous = graph.previous();
```

Prefer direct `T` injection when only the current value is needed. Inject `Graph<T>` when code needs parents,
children, descendants, history or staged updates. Resolving the graph itself costs the same model load as direct value
injection; relationships are fetched only when traversed. Typed ancestor lookup follows relationship identities first
and loads only the selected ancestor value. Every child is itself a graph, so `parent()`, `root()`,
`previous()`, `atStateIndex(...)`, `apply(...)` and `assertAndApply(...)` remain available at every placement.

`id()` is the collision-safe repository identity; `functionalId()` is the public ID from the current or last present
model value and omits repository affixes or parent scope. `stateIndex()` pins the complete graph read, while
`revisionStateIndex()` reports when the selected node revision became current.

Within a Model mutation, injected Graphs and synchronous `loadGraph`, `loadCurrentGraph` and `graph.current()`
reads on the same repository/namespace share the attempt's pinned boundary and staged state. Actual value and
relationship reads join its conflict dependencies, including empty collections. `current` does not open a second
snapshot mid-mutation. Outside mutations, ordinary event-handler reads remain event-bound; explicit current reads
open a fresh view for deliberate reconciliation, such as scheduling against current intent.

A Model that was changed on the basis of another Model is rebuilt from the value that was stored with the event, without
running that `@Apply` again. The next paragraph applies to events without such a value: those stored before, or by
a Runtime that does not support it.

During event-sourced reconstruction, synchronous Graph reads made by `@Apply` use that step's input context,
just like injected Models/Graphs. Earlier substeps in the same commit and payload-to-Model phase updates remain
visible; later changes, the current step's completed output and unrelated pending message-batch values do not.
This includes a dynamically discovered Model that the apply itself returns as a write. Current shortcuts stay in
this replay context too. Explicit historical views retain their requested boundary, and another repository or
namespace cannot borrow the replay context. Ordinary event handlers still see the state including their event.

Outside historical event handling, a new detached Graph establishes its snapshot against storage, not the age of a
cached root. Reading `get()` before `children(...)` therefore does not hide already committed relation changes.
Typed lazy loads pin on their first storage read; an untyped load pins when it resolves the root identity.
Once pinned, that Graph stays on its snapshot: use a new view to observe later commits.

A plain-value mutation may start from a coherent cached boundary. When a selected assertion declares the target as
`Graph<T>`, a new independent mutation with no already selected boundary starts from storage-current state before
assertions run. This also covers synchronous `loadCurrentGraph` reads of Models whose IDs the assertion discovers
from the target value, provided they use the same repository and namespace. A preceding current read in the handler
is not required: the new mutation establishes its own starting snapshot. Merely invoking
`loadCurrentGraph(...).assertAndApply(...)` while keeping plain assertion parameters does not provide this guarantee.

Graph injection cannot advance an already pinned attempt or an earlier substep's boundary. Current shortcuts share
that boundary and staged values; explicit historical reads and replay retain their existing context. Successful
decisions validate their relevant read dependencies at commit: RETRY reevaluates after a conflict; FAIL rejects.
An assertion that rejects on its plain Model parameters alone is not retried merely because newer state might allow it.
Thus Graph injection can avoid rejecting on stale cached input, but it does not prevent conflicts from later concurrent
writes. A cached snapshot can also precede the commit of another Model that a rule or `@Apply` reads, for example with
`loadGraph`. If the evaluation then fails, the SDK asks storage once what was committed since that snapshot and evaluates
the complete attempt once more if that can concern a Model it read. Otherwise the failure stands. This also applies to
nested `assertLegal` checks, whatever they read, and regardless of the conflict policy. It does not apply to an attempt
that starts from a Graph's own snapshot, such as the first attempt of `graph.stageChanges()`. An evaluation that succeeds on a cached
snapshot is only checked at commit, so a standalone `assertLegal` can still accept on it.
The ordinary plain-value cache path remains unchanged and relationships stay lazy. Pending state belongs to the
owning repository family and namespace, never another application's cache or batch.
See the invariant example at `/docs/sdk/entities/assert-legal`.

DOCUMENT-only mutations read authoritative documents without replaying published history. A simple single-target
write using built-in RETRY needs no extra namespace head read unless it requests an additional transactional
dependency. The first such read verifies the original document revision and pins one shared namespace boundary.
If that revision changed, the whole evaluation restarts eagerly, consuming the normal retry budget; assertions
and applies must therefore be repeatable. Once pinned, the boundary never moves.
Complex targets, known Graph dependencies, aliases, parent bindings, batches and custom conflict handling retain
eager preparation: one batched head read, with head/document preparation races retried at most eight times before
user code runs. An unavailable pinned document version fails explicitly; use EVENT_SOURCED for historical reads.
Deletion/cascade planning that loses such a version raises a terminal `ModelCommitConflictException`: no commit
submission or reevaluation, including under RETRY. `getReadConflict()` identifies the unavailable Model and pinned
boundary; `getResult()` is null because no storage rejection occurred. See `/docs/sdk/models/conflicts`.

Open `graph.current()` for the same Model without replacing the original Graph. Outside mutations it pins a new
current boundary during the call and captures pending batch changes; inside a mutation it shares that attempt's
boundary, staged values and read dependencies. It retains exact identity and owning repository/namespace, including
affixes and parent scope. A moved node gets the parents at that selected boundary; a deleted Model is empty. Filters,
mapped values, uncommitted edits on the source Graph and response context are not copied. Reapply presentation filters.
Unknown nodes and custom repositories without the required current-read capability fail explicitly.

Writes on a loaded Graph are stored when the call returns: `graph.assertAndApply(update)`, `graph.apply(update)` (skips
constraints and rules), `graph.update(...)` and `graph.delete()` are each a Model commit of their own and need no
`commit()`. They return the Graph as stored; the original Graph keeps showing its own state. Use
`graph.stageChanges()` to collect several changes, also in other Models of the Graph, look at the result and store them
with one atomic `commit()`. If a Model changed in the meantime, the commit repeats all staged changes in order on the
current state. A staged creation of a Model that exists by then is refused. A staged Graph that is not committed stores
nothing, so it also serves as a preview.

Inside `@Apply`, `@AssertLegal` and `@InterceptApply`, and on a historical Graph, `apply`, `update` and `delete` only
change the Graph in memory, also in a handler that such a method calls on its own thread. An apply or interceptor
returns the changed Graph to make it part of the running commit. `assertAndApply` always stores: inside `@Apply` as part
of the running commit, elsewhere as a commit of its own.

A `Message` is stored once: applying the same one again to its Model repeats nothing, and to a second Model is refused.
Give each Model the payload instead. This protection does not cover changes that are staged and committed again.
An update that an interceptor adds changes the Model of the Graph, unless it names another Model
than the intercepted update does.

Use `optional()`, `map(...)`, `mapIfPresent(...)` or `filterPresent()` for wrapper/value handling that must not load
relationships. `stream()` walks every placement lazily in deterministic order; `find(idOrAlias)` and
`find(idOrAlias, ModelType.class)` search primary IDs and `@Alias` values without hard-coding paths. For event-driven
before/after logic, use `previous()`, `hasChanged(selector)`, `previousValue(selector)` or `revisions()`. These APIs keep
`Graph<T>` for history and relationship context rather than injecting a persistence wrapper.

Returning a `Graph<T>` from a handler serializes the current model plus all explicitly named relationship paths.
Pathless relations remain queryable through the typed graph API but are intentionally absent from that JSON shape.
Use `selectPaths(...)`, `filterNodes(...)` or ancestor-preserving `filterBranches(...)` for immutable response views;
accepted model values are shared.
Annotate a model method with `@GraphProperty` when a serialized property is derived from the current graph or a typed
ancestor graph. It is evaluated only during graph serialization and reuses the graph already in memory.
For one response-wide lookup that several nodes consume, attach the already-batched result once with
`graph.withContext(value)` and read it inside the property method with `graph.context(ValueType.class)`; graph context
is immutable, shared across the view and never persisted as Model state.

Use `@Alias` for a current alternative identity of an independently stored model:

```java
@Model
record Project(
        @EntityId ProjectId projectId,
        @Alias(prefix = "external:") String externalId) {
}

Project project = Fluxzero.loadModel("external:123", Project.class).get();
```

The complete alias set is replaced atomically with each transition. Independent-model aliases are global and must be
unique; primary model IDs take precedence over equal aliases.

Current loads use the model cache and its long-polling update tracker. Event handlers use the event's exact model-commit
boundary:

```java
@HandleEvent
void on(RenameProject event,
        Project project,
        Graph<Project> graph) {
    // Exact state after this event, not latest state.
}
```

Directly affected event/notification models support `T` and `Graph<T>`. Use `Graph<T>` to observe an absent model after
logical deletion or to compare `get()` with `previous()`. An ordinary event without model-commit metadata may
inject directly addressed Models at one current pinned boundary. An event handled locally before it is stored has no
index to pin and reads current state. If a migration has linked an indexed global event to a
Model commit, the same injection resolves its exact historical state instead. Such an event is not implicitly a
complete graph-change subscription; that requires the durable Model commit metadata.

## Selective Graph navigation across applications

Use `children(path)`, `children(path, modelName)`, or `namedChildren(modelName)` for metadata-first
selection returning `List<Graph<?>>`. The corresponding `descendants`/`namedDescendants` methods traverse
deeper placements. Each accepts a final `boolean knownOnly`, defaulting to `true`: this selects only locally
known Model types, not necessarily every stored child. Pass `false` when a quota or inventory must include
unknown types:

```java
var reservations = graph.namedChildren("stock-reservation", false);
int count = reservations.size(); // No child values or historical events are loaded.
```

Names are exact resolved logical Model names, including any configured prefix, not serializer aliases or
Java supertypes. The same name in two applications denotes the same shared contract, not separate ownership.
Counting remains metadata-only even when that name is known locally but historical event classes are unavailable.
`modelName()` exposes the logical name; `knownType()` is empty for a locally unknown Model. Such nodes retain
IDs and relationship navigation, but reading their type/value/history or updating them fails explicitly.
Unknown does not mean absent or deleted. A known class likewise does not suppress replay or application errors.

Class-based selection matches locally known assignable types only, including when querying `Object.class`.
Unknown intermediate nodes do not hide known descendants. Direct child paths are exact (`null` means pathless);
descendant paths are root-relative slash-separated paths (`null` means all paths). Counts count placements:
a shared Model reached through different graph paths can occur more than once.

Selections share a pinned boundary and preserve mutation Graph relationship dependencies, including empty
results, add/remove/reparent and retries. Values are reconstructed only when requested at that boundary; no
automatic current-state fallback or unknown-event skipping occurs. Full Graph materialization/serialization
still requires the contracts for the values being materialized. Custom repositories without metadata navigation
retain their existing loading behavior and cannot promise unknown-type-safe selection.

The default repository resolves lazy root aliases from head metadata without replay. Initial lookup uses the
current alias table even for historical Model reads; the selected canonical ID or absence then remains fixed
with the value/relationship boundary. Alias reassignment cannot redirect that Graph. Inside a Model mutation,
consumed alias lookups also participate in commit conflict detection, including absent aliases, `id()` and
relation-only access. Exact-ID reads remain independent of alias mappings. Root lookup errors are not empty child
collections.

A Model/Graph lookup inside `@Apply`, or a Model/Graph parameter such as `@Association("email")`, that selects a Model
through an alias stores the ID of that Model in the event's metadata, next to a 16-bit hash that tells the lookups of
one update apart. A lookup of a type with aliases that finds
nothing is stored too. Replay therefore selects the same Model after the alias has moved, an erased owner stays absent,
and a lookup that found nothing still finds nothing. The looked-up value itself is never stored; lookups by primary ID
and unused lazy Graphs add nothing. Replay resolves the alias as it is by then for events
stored without this metadata, for an alias that the same update looks up with different results, for explicit historical
Graph lookups, for a Graph of which only `previous()` is read, and for the low-level `ModelRepository` methods `loadCurrent` and `loadGraph` with options: there is no
historical alias catalogue.
Remote alias navigation requires the accompanying Runtime update: alias heads use the existing general
transport to preserve both requested and canonical IDs; non-alias compact replies remain unchanged.


With metadata-capable repositories, `selectPaths(...)` selects before reconstruction: creating a view performs
no storage reads. Its paths are relative to the selected Graph, including a child Graph, and its ancestor placements
remain navigable. With the default repository, the first lazy child value read on each parent/relationship path does not start
sibling read-ahead. Continued traversal uses bounded batches shared across paths and Model types; selecting one
child does not promise that later reads will never prefetch siblings. Multiple relationships to the same Model
retain the path actually used for navigation. Custom repositories retain their existing value-based fallback. Exact-ID `find(...)` scans relationship metadata
before inspecting aliases; typed lookup registers the requested local contract and excludes unrelated unknown
types. Alias and parent-scoped functional-ID matching may still require values of matching types.
`sequenceNumber()` and `revisionStateIndex()` use pinned head evidence for still-lazy persisted nodes; pending
and custom revisions retain their own semantics.

The default repository discovers roots for `loadCurrentGraph(...)` and untyped `Fluxzero.loadGraph(id)` from
head metadata without replay. These factories pin their boundary during the call; later value and relationship
reads retain that boundary. Untyped root discovery still requires a locally known root Model contract. This
changes when values are reconstructed, not their authoritative persistence/replay contract or transaction scope.

Outside a mutation, `loadCurrentGraph` establishes a fresh storage boundary even when the root is cached;
an older root observation cannot prove unchanged relationships. Event-sourced root values remain lazy.
While one message is handled, a repeated `loadCurrentGraph` of the same Model returns the Graph resolved first,
until this application instance starts a Model mutation, commits or deletes a Model, or its Model update tracking
reports a newer change. A change made by another instance can be missing from that repeated call for a brief
moment; `graph.current()` always resolves again.
For a DOCUMENT-only root, the factory resolves its head and document coherently before returning and retains
that value: subsequent replacement or deletion cannot change the returned root. Relationships and descendants
remain lazy; this does not create historical document versions.
Within a mutation it instead reuses the attempt boundary and joins its readset.
An unpinned current value read retries the complete lookup a bounded number of times if its head and document
change during resolution. Historical, already pinned and mutation-shared reads never silently advance.
Persistent instability fails with an explicit platform error.

## Complete graph-change handlers

Use one unqualified `Graph<T>` parameter to subscribe to every durable change of that root or one
of its descendants. Context parameters such as `Message`, `DeserializingMessage`, `SerializedMessage`, `Metadata`, timestamps and users
may appear in any order without broadening the subscribed Model type:

```java
@HandleEvent
void projectChanged(Graph<Project> graph, Message message, Metadata metadata) {
    Graph<Project> before = graph.previous();
}
```

Creation has no previous graph; deletion supplies an empty current graph and the complete deleted graph through
`previous()`; moving a child invokes both old and new roots. The previous graph is commit-exact and does not depend on
cache depth. One handler object may declare several such methods for distinct root types. Adding an explicit event
payload turns the method back into ordinary payload handling with direct/ancestor Graph injection.

Custom context resolvers can override `ParameterResolver.isContextParameter(parameter)` to return `true`.
The flag describes the injected value; it is independent of handler specificity. Dynamic match and rejection rules
still apply. Existing custom resolvers default to ordinary payload/binding selection, as do JSON payload parameters.

Complete subscriptions select roots from the durable change targets and their current/previous parent relationships,
not from a unique ID property in the event payload. An event may therefore contain several typed IDs for the same
model (for example, `sourceId` and `destinationId`). Plain references do not create parent relationships: an unrelated
model change invokes no subscription for those IDs. An ordinary event without Model commit metadata also invokes none.
Explicit payload handlers retain their normal precedence and ambiguity checks; use `@Association` when their injected
Model or Graph must select one of several references. The same rules apply to `@HandleNotification`.

Cascade deletions use the same contract: a complete-change `Graph<Task>` handler sees an empty Task and its previous value even
when a Project deletion caused it. No parent-specific cleanup handler or extra public technical event is required.
The original domain event identifies the internal deletion boundary. Ordinary payload handlers keep their own event
boundary; a child updated and subsequently cascaded in one commit is observed at each change's own boundary. Surviving
shared ancestors also observe removal; an already deleted ancestor is not notified twice for the same deletion.
The cascaded child's `previous()` retains the state before its own deletion substep: its value is available, but
an ancestor already deleted in an earlier substep is no longer reachable. It does not rewind the whole commit.
This linkage is emitted by new commits, not retroactively added to older events. Suppressed event publication and
physical erasure are not new domain-event notifications. Handlers remain subject to normal retry/redelivery rules.

Exact historical value comparison requires stored Model history. With `EVENT_SOURCED` (also when combined with
`DOCUMENT`), previous values can be replayed after a cache clear; cache depth and snapshots do not automatically
prune Model events. `DOCUMENT` alone maintains current state, not document versions. Historical Graph views normally
use current DOCUMENT-only values when history is unavailable. Use `graph.strict(true)` or the application property
`fluxzero.model.graph.strict=true` to require exact history; `graph.strict(false)` restores ordinary reads. See
`/docs/sdk/models/temporal-graphs`.
An unavailable document then uses the current value of the same canonical ID, including a recreation, or `null`
after current deletion. Historical relationships and proven historical absence stay pinned. `previous()` can
therefore retain a historical boundary without providing an old document value. Use event sourcing when exact
before/after values are required. Physical erasure and unrelated replay failures remain strict.

## Search and graph composition

Read the central decision guide at `/docs/sdk/entities/graph-search` before selecting storage or query APIs. Its matrix separates persistence, indexed node documents, live composition and optional stored Graphs, with Java/Kotlin query examples and coordinated upgrade requirements.

Declare `@Model(searchable = true)` on the root to maintain canonical indexed nodes for it and its typed
composition descendants. `pathInParent` only defines composition. Node and related-content queries use the same
canonical sources. `searchable = false` means no independent request; participation through an ancestor still applies.
`SearchSettings(includeDescendants = false)` limits the root's request and Graph scope to itself.

Use `@HandleDocument` with a node value for node updates, or `Graph<T>` for root and included-descendant updates.
`source = DocumentSource.MODEL_STATE` explicitly selects internal state, including non-searchable DOCUMENT Models.
NONE handlers stitch current nodes after a durable notification; their `previous()` is unavailable. Returning an
unchanged Graph migrates evolved verified current nodes in every mode; affected projections follow durably. Set
`graphMigration = GraphMigrationTarget.PROJECTION` for only an ASYNC/AWAIT composition; that option is observational
at NONE. See `/docs/sdk/models/migration-testing` for concurrency and completion boundaries.
Ancestor-only content changes do not trigger a child Graph handler.

Identity-based Graph navigation needs neither searchability nor composition paths. Search Graphs follow composition
paths and read current documents, without inheriting an event handler's historical boundary or transaction readset.
Counts, grouped statistics and facets work in all modes; live statistics may read many documents. Broad child filters
or sorts can require many compositions before paging. Use stored materialization for those workloads.

## Rebuild the current search source

`graph.reindex()` refreshes this node's canonical source from latest committed state, including missing event-sourced
sources, without changing Model history. It ignores stale Graph values and staged updates. The customer selects IDs
or replays events; descendants are separate calls. A bounded consumer uses its fixed `maxIndexExclusive` to skip
already refreshed sources before replay. Follow the [cutover and replay contract](migration-testing.md#explicit-current-state-reindexing),
including draining old materializations. AWAIT completion waits for affected stored projections, including ancestors,
even when the cutoff skips the source write; other derived Graph work continues asynchronously.
