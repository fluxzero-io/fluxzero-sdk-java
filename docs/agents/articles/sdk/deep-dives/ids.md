# Typed IDs in depth

`io.fluxzero.sdk.modeling.Id`, `io.fluxzero.sdk.modeling.EntityId`, `io.fluxzero.sdk.modeling.Alias`

## Purpose

This article has the less common forms of an ID. Start with `/docs/sdk/manuals/ids`.

| Need | Use |
| --- | --- |
| An ID that is unique only below its owner, such as note 1 of an order | `@EntityId(parentScoped = true)` |
| Exactly one companion Model per owner, such as the progress of an order | `@EntityId(prefix = "progress-")` and `@Parent` on one field |
| A field that points to Models of several types | `Id<?>` |
| Several second identifiers, or one that can clash | `@Alias` on a list; `@Alias(prefix = "legacy-")` |

## An ID that is unique only below its owner

```java
@Model
@With
public record Note(@EntityId(parentScoped = true) NoteId noteId, @Parent OrderId orderId, String text) {
}

public record ChangeNote(@NotNull OrderId orderId, @NotNull NoteId noteId, @NotBlank String text) {
    @Apply
    Note apply(Note note) {
        return note.withText(text);
    }
}
```

Two orders can now both have note `1`. The ID alone does not say which note is meant, so a command carries both IDs.
`Fluxzero.loadModel(noteId)` fails for the same reason; go through the owner:

```java
Note note = Fluxzero.loadGraph(orderId).find(noteId, Note.class).map(Graph::get).orElse(null);
```

The owner is part of the stored ID. Do not use this for a child that can move to another owner.

## One companion per owner

A Model that exists at most once for each owner needs no ID of its own. It uses the ID of the owner, with a prefix to
keep the two apart:

```java
@Model
public record OrderProgress(@EntityId(prefix = "progress-") @Parent OrderId orderId, int percent) {
}

public record SetProgress(@NotNull OrderId orderId, int percent) {
    @Apply
    OrderProgress apply(@Nullable OrderProgress progress) {
        return new OrderProgress(orderId, percent);
    }
}
```

`@Nullable` makes the command create the companion the first time and change it after that. Without the prefix the
create is refused with `ID 'o1' is already used by an order.`

| Read it | Use |
| --- | --- |
| In a command with the `OrderId`, and in its rules | An `OrderProgress` parameter |
| By ID | `Fluxzero.loadModel(orderId, OrderProgress.class).get()` |

## A field that points to several types

```java
@Model
public record Comment(@EntityId CommentId commentId, Id<?> subject, String text) {
}
```

`subject` can be an `OrderId` in one comment and an `InvoiceId` in another. The type is stored with the value, so it
comes back as the same ID class, and `Fluxzero.loadModel(comment.subject()).get()` gives the right Model. In JSON:

```json
{"commentId": "c1", "subject": {"name": "Order", "id": "o1"}, "text": "Please call first"}
```

`name` is the stored name of the Model. An owner of several types works the same way; see
`/docs/sdk/deep-dives/parent`.

## More about aliases

```java
@Model
public record Voucher(@EntityId VoucherId voucherId, @Alias List<String> codes,
                      @Alias(prefix = "legacy-") String oldNumber) {
}
```

- **A list.** Each value finds the Model. When the list changes, a value that is gone no longer finds it.
- **A prefix.** The Model is found as `legacy-77`, not as `77`, so old number 77 cannot clash with another identifier.
- **An exact text.** `spring` does not find the voucher with code `SPRING`.
- **No value.** `null` and an empty list are skipped.
- **In a command.** A property with the name of the alias field finds the Model too: `UseCoupon(String code)` finds
  the coupon whose `@Alias` field is named `code`.

## Edge cases

- **An alias that is already used.** The command is refused with a technical `AliasCollisionException`, not with an
  error for the user.
- **An alias that equals the ID of another Model.** This is allowed. The ID then wins, so the alias does not find its
  Model. Use a prefix when that can happen.

## Do not

| Do not | Instead |
| --- | --- |
| Use `parentScoped` to get short numbers for people | A generated ID, and the number as `@Alias` |
| Give a companion Model its own generated ID | The ID of the owner with a prefix |
| Use `Id<?>` when only one type is possible | The typed ID |
| Change a prefix once there is data | A migration; stored Models keep the old ID |

## More

The Javadoc of `Id`, `EntityId` and `Alias` has the exact contract, including postfixes and IDs without upper and lower
case. Models that belong together are in `/docs/sdk/manuals/parent`.
