# Two commands on the same Model at the same time

`io.fluxzero.common.api.modeling.ModelConflictPolicy`, `io.fluxzero.sdk.persisting.eventsourcing.Apply#conflictPolicy`,
`io.fluxzero.sdk.modeling.Model#conflictPolicy`, `io.fluxzero.sdk.modeling.ModelCommitConflictException`

## Purpose

Two commands can read the same Model before either of them is stored. Fluxzero notices this when the second one is
stored, and by default runs that command again on the new state. You write no lock and no version check. Read this
article when a command must fail instead, or when a rule runs again more often than you want.

## When it happens

Seldom, for a command that is sent. A command that changes one Model gets the ID of that Model as its routing key
without anything, so the commands for one Model are handled one after another and cannot overtake each other. See
`/docs/sdk/manuals/routing-key`.

Two commands do meet in these cases:

- A command with `@Apply` methods for several Models has no Model ID as its key. Two such commands that touch the
  same Model can be handled at the same moment.
- A handler that changes a Model itself, with `Fluxzero.assertAndApply` or on a loaded Model, is not ordered by
  the Model.
- A rule that reads another Model, such as the owner or the children, depends on commands for that other Model.

## What happens then

```java
public record ChangeOrderDetails(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @AssertLegal
    void assertNotCancelled(Order order) {
        if (order.status() == OrderStatus.CANCELLED) {
            throw OrderErrors.cancelled;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withDetails(details);
    }
}
```

`ChangeOrderDetails` reads an order that awaits payment. Before it is stored, the order is cancelled by a handler
that applies `CancelOrder` itself. Fluxzero then runs `ChangeOrderDetails` again from the start: the rule now sees
a cancelled order and refuses the command. Without the second run the details of a cancelled order would change.

- The whole command runs again: every `@AssertLegal`, `@InterceptApply` and `@Apply`, also every part of a command
  that an `@InterceptApply` split up.
- A command runs at most four times: the first time and three more. After that the sender gets a
  `ModelCommitConflictException` and nothing is stored.
- A refusal by a rule is an answer, not a conflict. It is not tried again.

Because these methods can run more than once, they send no email, make no web request and schedule nothing. Do that
in an event handler, see `/docs/sdk/manuals/handlers`.

## Choose another policy

| Policy | When another command came first |
| --- | --- |
| `RETRY` (default) | The command runs again on the new state, rules included |
| `FAIL` | The sender gets a `ModelCommitConflictException`; nothing is stored and nothing runs again |
| `ACCEPT` | The rules do not run again; only `@Apply` runs again on the new state and the event is stored |

```java
    @Apply(conflictPolicy = ModelConflictPolicy.FAIL)
    Order apply(Order order) {
        return order.withDetails(details);
    }
```

Set it on one `@Apply`, on a `@Model` for all its commands, or for the application with the property
`fluxzero.model.conflictPolicy` (`FLUXZERO_MODEL_CONFLICT_POLICY`). The narrowest setting wins. When one command has
several `@Apply` methods with different policies, the strictest wins. The number of extra runs is
`fluxzero.model.maxConflictRetries` (`FLUXZERO_MODEL_MAX_CONFLICT_RETRIES`), `3` by default.

Use `FAIL` when the user must look at the new state before trying again. Use `ACCEPT` only when the rules of the
command cannot become false through another command, for example a counter: with `ACCEPT` a rule that passed on the
old state is not checked on the new one.

## What counts as read

A command runs again only when something it read was changed. What a rule or `@Apply` takes decides that.

| The method takes | Runs again when |
| --- | --- |
| A Model parameter, `Order order` | That Model changed |
| `graph.children(Shipment.class)`, for example to count | A shipment was added to or removed from the order |
| `graph.childModels(Shipment.class)` | A shipment was added or removed, or one of them changed |

Take the smallest read that the rule needs. A rule that only counts the children uses `children(...).size()`, so a
change inside one child does not make the command run again. An empty list is a read as well: a child that another
command adds in between makes the command run again.

Not covered: a search, a document that is not a Model, and an earlier state loaded with `Fluxzero.loadGraphAt`. A rule
that depends on one of those is not checked again when it changes.

## Edge cases

- **A create is tried again too.** Two commands that create the same Model: the second runs again, finds the Model
  and fails as a create on an existing Model. Running again does not turn a create into an update.
- **The sender of a tracked command.** When the command is handled by a consumer, the sender gets a
  `TechnicalException` and not the `ModelCommitConflictException` itself.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep a version number in the Model and compare it yourself | The default policy |
| Catch `ModelCommitConflictException` and send the command again | `RETRY`, with a higher `maxConflictRetries` if needed |
| Add a separate Model only to detect that two commands touch the same children | A rule that reads the children |
| Load every child to count them | `graph.children(Type.class).size()` |

## More

The exact contract, including several consumers in one batch and a document that disappears while a deletion is
prepared, is in the Javadoc of `ModelConflictPolicy`, `FluxzeroBuilder#configureModelConflictHandling` and
`ModelCommitConflictException`. Rules are in `/docs/sdk/manuals/assert-legal`, changes in `/docs/sdk/manuals/apply`,
children in `/docs/sdk/manuals/graph`.
