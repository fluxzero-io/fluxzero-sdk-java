# Kotlin Models And Updates

The Model lifecycle and commit rules are the same in Java and Kotlin. Use immutable data classes, typed IDs and
`copy(...)` for state changes. This example uses plain event-sourced `@Model`, without a direct current document.
Descriptive data belongs in a details value even for one field; identity stays on the Model. See
`/docs/sdk/models/state-kotlin` for selection criteria and a full example with ownership and retained details.

```kotlin
import io.fluxzero.sdk.modeling.EntityId
import io.fluxzero.sdk.modeling.Id
import io.fluxzero.sdk.modeling.Model
import io.fluxzero.sdk.persisting.eventsourcing.Apply
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank

class ProjectId(value: String) : Id<Project>(value, "project-")

@Model
data class Project(@EntityId val projectId: ProjectId, val details: ProjectDetails)

data class ProjectDetails(@field:NotBlank val name: String)

data class CreateProject(val projectId: ProjectId, @field:Valid val details: ProjectDetails) {
    @Apply
    fun apply() = Project(projectId, details)
}

data class RenameProject(val projectId: ProjectId, @field:NotBlank val name: String) {
    @Apply
    fun apply(project: Project) = project.copy(details = project.details.copy(name = name))
}

data class DeleteProject(val projectId: ProjectId) {
    @Apply
    fun apply(project: Project): Project? = null
}
```

Creation without a current Model requires absence; the non-null update parameter requires an existing Model. A
nullable Model parameter deliberately allows either state. Returning `null` logically deletes the value while event
storage/publication follows the configured policy. Do not use `Unit` for an apply result.

Commands with applicable Model applies are handled automatically. Add `@HandleCommand` only when the handler owns
actual orchestration; call `Fluxzero.assertAndApply(command)` once, or return its asynchronous counterpart's future.
Keep `@Apply` deterministic: generate IDs before constructing the command and perform no I/O, nested writes or
side effects inside applies.

Use `@field:NotNull`, `@field:NotBlank` and `@field:Valid` for payload constraints as appropriate; Kotlin non-null
types alone do not document every runtime request validation requirement. Put business invariants in `@AssertLegal`.

`Fluxzero.loadModel(projectId)` returns a `Graph<Project>`: `get()` reads the value and the same Graph gives access to
relationships and history, which are read on demand. Prefer separate `@Model` types for new domain state, connected through
`@Parent`: their histories remain independent as relationships change. `@Member` remains supported and is not
deprecated; use it for an embedded entity that deliberately shares the root's complete lifecycle, or for nested
handlers stored with their `@Stateful` parent. Plain details values need neither annotation.
