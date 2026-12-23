# @Parent in depth

`io.fluxzero.sdk.modeling.Parent`

## Purpose

This article has the less common relations between Models. Start with `/docs/sdk/manuals/parent`.

| Need | Use |
| --- | --- |
| A child of several owners of one type | A `Set` of IDs with `@Parent` |
| An owner of one type or another | `@Parent(types = {Order.class, Project.class}) Id<?> ownerId` |
| Two owners of the same type, each with its own meaning | Two `@Parent` fields, each with a `pathInParent` |
| A tree, such as folders in folders | A `@Parent` with its own type |

## Several owners of one type

```java
@Model
@With
public record Document(@EntityId DocumentId documentId,
                       @Parent(deleteOnParentDeletion = false) Set<ProjectId> projectIds) {
}
```

The document is a child of each project in the set. Adding or removing an ID in an `@Apply` changes that. Without
`deleteOnParentDeletion = false` the document is deleted as soon as **one** of its projects is deleted. In a graph,
`parents()` gives all owners; `parentModel(Project.class)` fails when there is more than one.

## An owner of one type or another

```java
@Model
public record Attachment(@EntityId AttachmentId attachmentId,
                         @Parent(types = {Order.class, Project.class}) Id<?> ownerId, String fileName) {
}
```

The type of the ID decides who the owner is: `new AddAttachment(id, new OrderId("o1"), "photo.png")`. In JSON the ID
says so itself:

```json
{"attachmentId": "a1", "ownerId": {"name": "Order", "id": "o1"}, "fileName": "photo.png"}
```

A method that takes the owner as parameter marks it `@Nullable`, because it is only there for one of the types.

## Two owners of the same type

```java
@Model
@With
public record Transfer(@EntityId TransferId transferId,
                       @Parent(pathInParent = "outgoing") AccountId fromId,
                       @Parent(pathInParent = "incoming") AccountId toId, boolean confirmed) {
}

public record ConfirmTransfer(@NotNull TransferId transferId) {
    @AssertLegal
    void assertOpen(Transfer transfer, @Association("outgoing") Account from, @Association("incoming") Account to) {
        if (from.closed() || to.closed()) {
            throw TransferErrors.accountClosed;
        }
    }

    @Apply
    Transfer apply(Transfer transfer) {
        return transfer.withConfirmed(true);
    }
}
```

`@Association` names the `pathInParent`, not the field. Without it the command fails, because both accounts fit. In a
graph, name the list: `graph.childModels("incoming", Transfer.class)`.

## A tree of one type

```java
@Model
public record Folder(@EntityId FolderId folderId, @Parent(pathInParent = "folders") FolderId parentId, String name) {
}
```

A folder without a `parentId` is a root. Deleting a folder deletes everything below it. A folder cannot end up below
itself: Fluxzero refuses that change with a technical error. Add an `@AssertLegal` when users can move folders, so
that they get a clear message.

## What the rules check exactly

The rules look at the state after the command:

| Rule | Allowed | Refused |
| --- | --- | --- |
| `required = true` | One command that creates the owner and the child | A child whose owner is not named or does not exist |
| `maxChildren = 1` | A move to an owner without such a child | A move to an owner that already has one |
| `preventParentDeletion = true` | One command that deletes the owner and the child | A command that deletes only the owner |

`preventParentDeletion` is stronger than `deleteOnParentDeletion`: the child is not deleted along with its owner.

## An owner that is deleted while the child stays

With `deleteOnParentDeletion = false` the field of the child keeps the ID of the deleted owner, but
`parentModel(Product.class)` is empty. To clear the field, send a command that changes the child.

This option counts when `@Apply` returns `null`. Erasing data for good with `ModelDeletionCascade.DESCENDANTS` takes
every child, also the ones with `deleteOnParentDeletion = false`; see `/docs/sdk/guides/erase-personal-data`.

## Other options

| Attribute | Use it to |
| --- | --- |
| `validateAncestors` | `false` takes the child out of the `cascade` rules above it; see `/docs/sdk/deep-dives/assert-legal` |
| `propagateSearch` | `false` keeps the child out of the search of its owner; see `/docs/sdk/deep-dives/search` |
| `value` | Name the owner type when the field is a `String`: `@Parent(Order.class) String orderId` |

## Do not

| Do not | Instead |
| --- | --- |
| One nullable `@Parent` field for each possible owner type | One field with `types` |
| Use a `Set` of owners when one of them really owns the child | A single `@Parent`, and typed IDs without `@Parent` for the rest |
| Leave a `Set` of owners with the default deletion without thinking | `deleteOnParentDeletion = false` when the child must outlive one owner |

## More

The Javadoc of `Parent` has the exact contract. IDs that are unique only below their owner are in
`/docs/sdk/manuals/ids`.
