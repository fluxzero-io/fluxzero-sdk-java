# Protected data in depth

`io.fluxzero.sdk.publishing.dataprotection.ProtectData`,
`io.fluxzero.sdk.persisting.repository.ModelRepository`

## Purpose

This article has what happens to protected data when a Model is deleted, and the less common cases. Start with
`/docs/sdk/manuals/protected-data`. The steps to erase the data of one person are in
`/docs/sdk/guides/erase-personal-data`.

| Need | Use |
| --- | --- |
| Protect only a part of a details value | `@ProtectData` on the fields inside it |
| Delete a Model and every Model below it | `planDeletion(id, ModelDeletionCascade.DESCENDANTS)` and `deleteModel(plan)` |
| Delete one Model without children | `deleteModel(id, ModelDeletionCascade.NONE)` |
| Keep a child | Set its `@Parent` field to `null` first |
| Erase with an older `fluxzero.defaults.version` | Two properties; see "Older defaults versions" |

## Protect a part of a details value

```java
public record CustomerDetails(@ProtectData String name, @ProtectData String email, String plan) {
}
```

The field of the command keeps its own `@ProtectData`. After the erasure `name` and `email` are `null`, and `plan` is
still there.

## Lifetime of a protected value

A command with `@Apply` and its event share one stored value. It stays as long as the Model needs it, and is erased with
the Model. A value that another Model also uses stays until that Model is deleted too. A command whose `@Apply` changes
nothing loses its value once it is handled.

When a `@HandleCommand` method handles the command, the command has a stored value of its own, apart from the event that
the handler applies. Deleting the Model leaves the value of the command. Put `@DropProtectedData` on that handler: the
value of the command is gone when the handler ends, and the Model keeps that of its event.

## What a deletion erases

`planDeletion` collects the Model and every Model below it, at any depth, and changes nothing. `plan.getModelCount()`
and `plan.getSampleModelIds()` tell what goes. `deleteModel(plan)` deletes them with their protected values.

| Afterwards | |
| --- | --- |
| `Fluxzero.loadModel(id)` of a deleted Model | Gives an empty Model |
| A search | Does not find it |
| A handler that gets an old message later, such as in a replay | Gets `null` in the protected fields |
| The messages in the log | Stay, without the protected values |
| A Model that only has the ID in a field, without `@Parent` | Still exists |
| What a handler copied to another Model, a document, another message or a log line | Still exists |

- **A second deletion**, or one of a Model that never existed, does nothing and gives no error.
- **The ID cannot be used again.** A command that creates a Model with that ID fails with an `IllegalStateException`.

## Keep a child

The plan takes every child, also one with `@Parent(deleteOnParentDeletion = false)`. First send a command that sets the
`@Parent` field of the child to `null`, and make the plan after that.

`deleteModel(id, ModelDeletionCascade.NONE)` deletes one Model without a plan. All its children stay, with their
protected values. `DESCENDANTS` without a plan is refused.

## Older defaults versions

With a `fluxzero.defaults.version` before `2026.12.20`, deleting a Model leaves the protected values. Set
`fluxzero.protectedData.manageLifecycle` and `fluxzero.protectedData.dropOnModelDeletion` to `true` to erase them
without raising the version. Values that were stored before that are not erased.

## Edge cases

- **`@ProtectData` that is added later.** Messages that were stored without the annotation hold the value itself, and
  keep it when the Model is deleted.
- **In a test.** `expectEvents` compares an event with its protected values. With the property
  `fluxzero.test.restoreProtectedData=false` on the fixture it compares what is stored, with `null`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `ModelDeletionCascade.NONE` for a Model with children to erase a person | A plan with `DESCENDANTS` |
| Keep personal data in a Model that must stay, such as an order in the bookkeeping | Only the ID of the customer |

## More

What a handler gets when a value is missing is in `/docs/sdk/validation/protected-data`.
