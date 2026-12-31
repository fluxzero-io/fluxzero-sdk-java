# Model state and lifecycle (Kotlin)

## Core rules

1. Implement model state as immutable data classes and value objects. An `@Apply` returns a new value.
   A Model is refused at startup if it has a `@Member var` in a class that is not a data class, or in a data
   class that also has properties in its body, other than `by lazy`: those would not be copied.
2. Put action-specific `@AssertLegal`, `@InterceptApply` and `@Apply` methods on the command/update payload by default.
3. Keep `@Apply` pure and deterministic. It is reused during event sourcing.
4. Do not load, search, publish or perform I/O from `@Apply`.
5. Choose every business-model boundary by lifecycle first. Business state that can be created, changed, retained, deleted, or whose
   history matters independently is a separate `@Model`, even when it is normally placed in a parent's collection.
6. Treat a meaningful identity, separate retention, or independent updates as evidence for that boundary, not as
   competing criteria. A child without a globally unique functional ID can use `@EntityId(parentScoped = true)`.
7. Use `@Member` only when creation, every change, history, stream, document, cache, retention, and deletion all
   deliberately belong to the root. Collection shape, searchability, storage choice, and update frequency never make
   independently living state a member.
8. Use typed `Id<T>` values. The exact `Id.toString()` is the persisted model identity.

## Choose the owner before the lifecycle boundary

First distinguish business facts from integration execution. A payment capture or refund obligation belongs in a
Model; provider attempt IDs, idempotency keys and retry progress usually belong in a `@Stateful` workflow. Choose
Model versus Member only after deciding that the state belongs in the domain. See
[stateful handlers](https://fluxzero.io/docs/guides/modeling-and-persistence/stateful-handlers) for durable effects and recovery.

## Choose details, configuration and state

Business details copied into Model state belong in a cohesive immutable value object, even if it initially contains
only `name`. Choose the group by domain meaning and shared validation, not by field count or Java/Kotlin type.

| Kind of field | Put it where | Examples and boundary |
| --- | --- | --- |
| Descriptive business data | A details value object | `ProjectDetails(name, description)`; start with `ProjectDetails(name)` if that is all the product needs. |
| Configuration / desired policy | A focused settings value object | `NotificationSettings` groups related choices; do not mix unrelated settings into descriptive details. |
| Identity | On the Model, with a typed ID | `@EntityId ProjectId projectId` is not an editable detail. |
| Relationships | An explicit typed reference on the Model | `ownerId` or `@Parent workspaceId`; a reference is not the related Model's details. |
| Current status / control | A simple Model field, or a focused state value when several fields form one invariant | `archived`, `status`, `completedAt`; a business date such as a requested delivery date belongs with its business details instead. |
| Execution bookkeeping | Decide whether it is domain state or workflow memory first | Provider correlation, retries and pending effects usually belong in `@Stateful`; an independent attempt lifecycle alone does not justify a business Model. |

A boolean can be a user preference or observed state; a timestamp can be business input or execution bookkeeping.
Their meaning decides placement. A details object is not a bag for every field left over after the ID.
Use multiple small named values when the concepts differ. It has no independently addressable lifecycle:
plain `ProjectDetails` needs neither `@Model`, `@EntityId` nor `@Member`. Replacing that value is a change to
its owning Model, not a separate entity update. The Model/Member lifecycle rules still apply to actual entities.

## Define a model

```kotlin
@Model
data class Project(
    @EntityId val projectId: ProjectId,
    val details: ProjectDetails,
    val ownerId: UserId
)

data class ProjectDetails(
    @field:NotBlank val name: String,
    @field:Size(max = 500) val description: String?
)
```

Kotlin uses `copy` and Jakarta Validation's `@field:` use-site targets. Required constructor values are non-null.
`ProjectId` and `UserId` are application-owned typed IDs; `Sender` is the application's authenticated `User`
implementation exposing `userId()`. Keep ordinary ID boilerplate out of feature examples.

## Create and change details

The creation command carries the whole details value and uses `@Valid` to cascade into its constraints.
A focused `RenameProject(id, name)` is still the right contract for renaming: command shape expresses intent,
not the stored object's shape. Validate its new name and replace only that field of the existing details.
Keep the description, identity and owner unchanged; do not construct an otherwise empty replacement details object.
Reserve whole-details replacement for an operation that intentionally edits the whole group.

```kotlin
data class CreateProject(
    val projectId: ProjectId,
    @field:Valid val details: ProjectDetails
) {
    @Apply
    fun apply(sender: Sender) = Project(projectId, details, sender.userId())
}

data class RenameProject(
    val projectId: ProjectId,
    @field:NotBlank val name: String
) {
    @AssertLegal
    fun assertOwner(project: Project, sender: Sender) {
        if (project.ownerId != sender.userId()) {
            throw UnauthorizedException("Not allowed to rename project")
        }
    }

    @Apply
    fun apply(project: Project) =
        project.copy(details = project.details.copy(name = name))
}
```

Bean constraints validate incoming values; `@AssertLegal` protects state-dependent rules such as ownership.
`@Apply` only constructs the new immutable state. For a rule involving both the changed field and retained fields,
validate that combined candidate in `@AssertLegal` as well; a field constraint alone cannot express that rule.
The SDK does not automatically validate every returned Model. Enable cascaded bean validation at each input boundary
that accepts details; simply annotating a field inside `ProjectDetails` does not cascade from an unannotated command.

Validation assumes the payload can first be deserialized. The default serializer normalizes blank strings to null;
a serialized blank for Kotlin's non-null `name` is rejected during deserialization, before bean validation.
Do not assume that rejection has the same exception type as a locally validated command.

This is a modeling convention, not a new SDK restriction. For already stored Models, moving `name` to `details.name`
changes serialized shape and query paths: plan the appropriate event/document upcasting or migration rather than
silently renaming fields in an existing application's history.

## Defaults and further reading

Start with plain `@Model`; keep optional storage and projection settings out of ordinary state declarations.
Only introduce them when a query or other concrete requirement needs them. Read `/docs/sdk/models/configuration`
for those options, and `/docs/sdk/entities/graph-search` when choosing a query.
Use independent Models with `@Parent` for relationships; the developer relationship guide covers the specialized
embedded-member case.
