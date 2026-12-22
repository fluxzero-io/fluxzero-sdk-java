# Model deletion and erasure

This contract applies to both Java and Kotlin applications.

## Deletion

- Returning `null` from `@Apply` is logical deletion and preserves history.
- Logical parent deletion recursively deletes children whose relevant `@Parent` keeps the default
  `deleteOnParentDeletion = true`. This follows pathless relations and shared descendants too; a shared descendant is
  deleted when any owning parent disappears. Moving a child away in the same atomic commit preserves it.
- `modelRepository().deleteModel(id, NONE)` physically erases that model's stream, current document, snapshots and
  cache state while leaving the global event log untouched. With `fluxzero.protectedData.dropOnModelDeletion=true`,
  the last referencing Model also releases newly managed event values. Older unmarked values remain.
- Physical descendant erasure remains a separate destructive operation and requires `planDeletion(...)` followed by
  confirmation/execution of that exact plan.
- A `DESCENDANTS` plan follows every `@Parent` relation, also one with `deleteOnParentDeletion = false`; that policy
  applies to logical deletion only. `plan.getExternallySharedModelCount()` counts selected Models that also have a
  parent outside the selection. To keep such a child, set its parent reference to `null` before planning, or delete
  the other Models one by one with `NONE`.
- Erasure fences prevent delayed document, snapshot or projection writes from resurrecting deleted data.
- Relations closed by parent deletion remain discoverable for later descendant erasure, including nested logical
  cascades. Earlier ordinary detachments or moves are not added back to the deleted tree.
- Always inspect the deletion plan before confirming it. Upgrading does not repair missing lineage markers written
  by older implementations; an already logically deleted tree needs separately verified scope before erasure.

Physical erasure does not emit a domain transition or a root Graph tombstone. In the Runtime, an existing stored
Graph of a surviving ancestor can retain the erased child until its projector catches up; completion of
`deleteModel()` alone does not wait for that refresh. Wait for every affected registered ancestor projection to
reach the deletion result’s state index before treating those stored Graphs as refreshed. Independently maintained
read models and external copies require their own cleanup.

## Confirm the protected values policy

For an explicit choice, use `planDeletion(id, ModelDeletionCascade.DESCENDANTS, true)` and inspect
`plan.isDropProtectedData()` together with the selected Models before calling `deleteModel(plan)`.
The plan fixes both choices across retries. A direct delete accepts the same third argument.

Passing `false` unlinks the selected Models and retains the values. Later cleanup through those Models
is impossible. Only links in the value’s own namespace count. Without Runtime support, a version-derived
default retains values and an explicit `true` fails. See [protected data](../validation/protected-data.md)
for registration, rollout and automatic command cleanup.
