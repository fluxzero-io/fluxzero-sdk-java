# @Apply

`io.fluxzero.sdk.persisting.eventsourcing.Apply`

Creates, changes or deletes a Model. Put the method in the command payload. Fluxzero handles such a command
automatically: it resolves the Model from the command's typed ID, runs the command's `@AssertLegal` checks, calls
`@Apply`, commits the result and publishes the command as event. A command that leaves every Model unchanged
publishes no event.

**Use for:** every Model change. **Goes on:** a method in the command payload (default), or a method on the Model
when several commands share the same transition.

## Shapes

The parameters and return value decide what the method does.

| Purpose | Signature | Result |
| --- | --- | --- |
| Create | `Task apply()` | The Model must not exist yet |
| Update | `Task apply(Task task)` | The Model must exist |
| Create or update | `Task apply(@Nullable Task task)` | Either |
| Delete | `Task apply(Task task)` returning `null` | The Model is deleted |
| Several Models | One `@Apply` method per Model type | One atomic commit |
| A varying set of Models | `List<Child> apply(Graph<Root> root)` | Each returned Model is written |

```java
public record CreateTask(@NotNull TaskId taskId, @NotNull ProjectId projectId, @NotNull @Valid TaskDetails details) {
    @Apply
    Task apply(Project project, Sender sender) {
        return new Task(taskId, projectId, details, sender.userId(), null, false);
    }
}

public record CompleteTask(@NotNull TaskId taskId) {
    @Apply
    Task apply(Task task) {
        return task.withCompleted(true);
    }
}

public record DeleteTask(@NotNull TaskId taskId) {
    @Apply
    Task apply(Task task) {
        return null;
    }
}
```

```kotlin
data class CompleteTask(@field:NotNull val taskId: TaskId) {
    @Apply
    fun apply(task: Task): Task = task.copy(completed = true)
}
```

## Parameters you can inject

| Parameter | Gives |
| --- | --- |
| The Model type, such as `Task` | Current state of the Model the command's typed ID points to |
| Another Model type, such as `Project` | That Model, found through a typed ID in the command or a `@Parent` of the target; it must exist |
| `@Nullable` Model | The Model, or `null` when it does not exist |
| `Graph<T>` | The Model with lazy access to its parents and children |
| The application's `Sender` | The user who sent the command |
| `Instant` | The time of the command; use this, not the clock |
| `@Association("sourceId") Account source` | Selects the Model when two properties in the command have the same ID type |

## Rules

- Return a new immutable value. The return type must be the Model type; `void` is not a Model change.
- Keep the method pure. It runs again when the Model is rebuilt from its events, so do not search, call services,
  send messages, read the clock or generate IDs in it.
- A create against an existing Model, or an update against a missing one, is rejected. Declare the parameter
  `@Nullable` when both are intended.
- Do not add a `@HandleCommand` for the command. Write a handler only for real orchestration, and call
  `Fluxzero.assertAndApply(command)` once from it.
- Put refusals in `@AssertLegal`, not in `@Apply`.

## Options

Leave these at their defaults unless a requirement names them.

| Attribute | Default | Change it to |
| --- | --- | --- |
| `disableCompatibilityCheck` | `false` | Skip the exists/does-not-exist check for a deliberate advanced case |
| `ancestorValidation` | `DEFAULT` | `DISABLED` to exempt this change from a parent's `@AssertLegal(cascade = true)` rules |
| `conflictPolicy` | `DEFAULT` | Choose `RETRY`, `FAIL` or `ACCEPT` for concurrent changes of this command |
| `automaticHandling` | `DEFAULT` | `DISABLED` when an explicit handler owns the command |
| `eventPublication`, `publicationStrategy` | `DEFAULT` | Control whether and how the applied command is published as event |
| `graphProjectionCompletion` | `DEFAULT` | `AWAIT` to wait for stored Graph projections |

## Related

- Check a command before it applies: `/docs/sdk/entities/assert-legal`
- Skip or rewrite a change: `/docs/sdk/entities/intercept-apply`
- Multi-Model commits, cascading rules and conflicts in detail: `/docs/sdk/models/actions-java`,
  `/docs/sdk/models/actions-kotlin`
- Replay behavior and reads inside a transition: `/docs/sdk/entities/apply`
