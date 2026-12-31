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

Writes on a loaded Graph are stored when the call returns: `graph.assertAndApply(update)`, `graph.apply(update)` (skips
constraints and rules), `graph.update(...)` and `graph.delete()` are each a Model commit of their own and need no
`commit()`. They return the Graph as stored; the original Graph keeps showing its own state. The function
of `graph.update(...)` gets the current value, which can be newer than the Graph shows, and can run more than once. It can
read other Models, but storing another change inside it fails with an `IllegalStateException`. Use
`graph.stageChanges()` to collect several changes, also in other Models of the Graph, look at the result and store them
with one atomic `commit()`. If a Model changed in the meantime, the commit repeats all staged changes in order on the
current state. A staged creation of a Model that exists by then is refused. A staged Graph that is not committed stores
nothing, so it also serves as a preview.

An update through a Graph only changes Models of the type of that Graph. If its `@Apply` methods also change other types,
those changes are left out; use `Fluxzero.assertAndApply(update)` to store everything that an update changes.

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
