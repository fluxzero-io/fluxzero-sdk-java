# Applying Model changes

`@Apply` describes a deterministic immutable transition. A factory without current state creates; a method requiring
current state updates; returning `null` logically deletes. A nullable state parameter permits an intentional upsert.
`void` is not a Model transition.

```java
public record CompleteTask(TaskId taskId) {
    @Apply
    Task apply(Task task) {
        return task.withCompleted(true);
    }
}
```

```kotlin
data class CompleteTask(val taskId: TaskId) {
    @Apply
    fun apply(task: Task) = task.copy(completed = true)
}
```

Fluxzero resolves the target from the typed ID. Creation against existing state and update against absent state fail
unless deliberately configured otherwise. `@Apply(disableCompatibilityCheck = true)` removes the automatic signature
check; it does not make a factory an overwrite or make an implementation safe for null input.

Payload applies can be followed by Model applies. Multiple applicable transitions can update independent Models in
one commit. Keep the transition deterministic because event-sourced reconstruction can run it again. Inject required
Models/Graphs and persisted message context when their identity is available for injection. Synchronous
`loadGraph`, `loadCurrentGraph` and `graph.current()` reads on the operation's repository/namespace are supported
when the target is discovered during the transition. During replay they see the original step's input, including
earlier steps in the same commit and the current phase's staged values, never the event's own completed output.
Ordinary synchronous Model loads share that input and conflict scope. Use canonical IDs for dynamic loads that must survive alias reassignment. Explicit current Model reads, search, random IDs, external services and a wall clock remain
independent of the replayed input.

Inject `Sender` for actor-dependent state and `Instant` for the stored message time. Avoid ambient user state.
Use `@AssertLegal` for business refusals and `@InterceptApply` to transform, suppress or expand the accepted update.
Injected dependencies participate in the Model operation's conflict contract; arbitrary search does not.

When an `@Apply` uses more than the update and its own Model, the commit also stores the resulting value with the event.
Examples are an injected or loaded other Model, a Graph, the message metadata, a user that the message does not carry or
only identifies by ID, search, `Fluxzero.currentTime()` or `Fluxzero.generateId()`, a stored schedule, a key-value or event
store, `ApplicationProperties`, or a parameter from your own `ParameterResolver`. Rebuilding then takes that value and does not run the `@Apply` again. Changing such an `@Apply` later therefore
does not change what it already stored. An `@Apply` that only uses the update and its own Model does run again.
The SDK does not see what other libraries, static state, self-started threads, `DeserializingMessage.getCurrent()`,
`Graph.isLoading()`, or the clock and identity provider of `Fluxzero.get()` supply. Use `Fluxzero.currentTime()` and `Fluxzero.generateId()` instead.
Changing the fields of the Model incompatibly needs an upcaster for the stored values as well; an unreadable value fails
the load with a `ModelReadException`. The Model class can move or be renamed while its logical name stays the same. A value
of which a field differs after it is serialized and read back, such as a `transient` or ignored field, is not stored; a
warning says so. The same holds for a `SortedSet` or `SortedMap` with its own comparator, if natural order differs. This needs a Runtime that
announces support in the WebSocket handshake; with an older one, and for events stored before, the SDK runs the `@Apply`
again on the recorded input. With such a Runtime, an update through a Graph is refused if only the Graph identifies the Models
that it uses, because it could not be read back. Put their IDs in the update, or upgrade the Runtime.

`Fluxzero.assertAndApply(...)` and `assertAndApply`, `apply`, `update` and `delete` on a loaded Graph await their Model
commit. A value staged with `graph.stageChanges()` or changed inside a running Model operation is not evidence of
durability. Keep external effects
behind durable intent and use the commit/effect article for delivery and recovery. The language-specific Model action
articles cover automatic handling, explicit orchestration and atomic multi-Model updates in detail.
