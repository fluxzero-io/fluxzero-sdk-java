# Loading Models And Temporal Graphs

## Loading and event parameters

```java
Project project = Fluxzero.loadModel(projectId).get();

Graph<Project> graph = Fluxzero.loadGraph(projectId);
Project sameProject = graph.get();
String publicId = graph.functionalId();
List<Task> tasks = graph.childModels("tasks", Task.class);
Graph<Project> previous = graph.previous();
```

Prefer direct `T` injection when only the current value is needed. Inject `Graph<T>` when code needs parents,
children, descendants, history or staged updates. A lazy Graph can resolve identity and revision metadata without
reconstructing its value; relationships are fetched when traversed. Typed ancestor lookup follows relationship identities first
and loads only the selected ancestor value. Every child is itself a graph, so `parent()`, `root()`,
`previous()`, `atStateIndex(...)`, `apply(...)` and `assertAndApply(...)` remain available at every placement.

`id()` is the collision-safe repository identity; `functionalId()` is the public ID from the current or last present
model value and omits repository affixes or parent scope. `stateIndex()` pins the complete graph read, while
`revisionStateIndex()` reports when the selected node revision became current.

For selective, cross-application reads, use the detailed Java or Kotlin Graph guide under `/docs/sdk/models`.
Path/name queries and explicit unknown-node inclusion can inspect relationship metadata without unrelated replay.
Known-only results may omit stored children; use `knownOnly = false` for complete metadata counts in the selected
scope. Full serialization and value reads still require compatible contracts.
Only actually inspected relationships become transactional membership dependencies, including empty selections.
With the default repository or a custom resolver supporting metadata navigation, current factories and
`selectPaths(...)` preserve their pinned boundary without eager root replay; revision getters use available head
evidence. Custom repositories without that capability retain their existing materialization fallback. These are not
implicit document-backed value reads.

Within a Model mutation, synchronous `loadGraph`, `loadCurrentGraph` and `graph.current()` reads on its repository
share the attempt's snapshot, staged state and inspected read dependencies. Current shortcuts do not advance an
ongoing mutation's boundary. Outside mutations, ordinary event reads stay event-bound; explicit current reads open
a fresh view for reconciliation, such as checking current schedule intent. See `/docs/sdk/entities/assert-legal`
for binding, conflict policy and the limits of separate search/state reads.

Writes on a Graph that application code loaded are stored when the call returns: `graph.apply(update)` (no
assertions), `graph.update(...)`, `graph.delete()` and `graph.assertAndApply(update)` are each one durable Model commit
and need no `commit()`. The entity of `Fluxzero.loadModel(...)` behaves the same. Inside a running Model operation
(`@Apply`, assertion, `@InterceptApply`, atomic callback) `apply` only previews and `update`/`delete` stage a change
that the interceptor returns. `graph.immutable()` gives that preview-and-stage behaviour anywhere; its `commit()` stores
all staged changes, also across Models, as one atomic commit.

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
