# Model commands in depth

Use `/docs/sdk/manuals/apply` for the usual command: one `@Apply` per Model that changes. This article explains
what happens when a command has several steps, returns a variable number of Models, or uses rules on a parent.

## One command, one operation

A Model parameter is a read. Only a Model returned by an `@Apply` changes. When the command and the Model both
have an `@Apply`, the command's method runs first. The Model's method receives that result, not the original state.
The changes are stored together; a refusal leaves all the Models as they were and publishes no change event.

Return an ordered list of payloads from `@InterceptApply` when one command represents several domain facts.
Each part has its own rules and applies. Later parts see the changes of earlier parts, including deleted children.
The list is one atomic operation, not a series of independently sent commands. Do not send commands from the
interceptor. See `/docs/sdk/manuals/intercept-apply`.

With the newest defaults, rules on the input run before its interceptor, even when it replaces or suppresses the
input. The replacement payloads still have their own rules. A suppressed input makes no change.

## Check the final result

An ordinary `@AssertLegal` checks the state before its step. With `afterHandler = true`, it checks the final state
of the whole Model operation, after every part of a split command. It does not check the intermediate state after
just its own part.

```java
@AssertLegal(afterHandler = true)
void assertLimit(Order order) {
    if (order.completed() > 1) {
        throw OrderErrors.tooMany;
    }
}
```

This rule can guard an operation that removes a shipment and increments the order's completed count. If the final
count is too high, neither change is stored. `OrderErrors.tooMany` is the domain's `IllegalCommandException`
constant. Keep each rule separate; the method only reads and throws.

For example, a split operation may temporarily leave a quantity negative and then restore it. A final-state rule
accepts the operation when the final quantity is valid. An immediate rule on a later part sees the intermediate
state instead. Choose the phase that expresses the business rule; do not rely on the order of methods in a class.

This boundary is one Model operation. It does not make several commands sent by a handler one transaction.
`Fluxzero.assertLegal` checks immediate rules only; it is not a reservation and does not run the changes.

## Change a child and its parent

Give the command the IDs of both Models when it deletes the child and changes the parent. Check that they belong
together. This keeps the parent a direct target when the child's relation disappears.

```java
public record CompleteShipment(ShipmentId shipmentId, OrderId orderId) {
    @AssertLegal
    void assertOrder(Shipment shipment) {
        if (!shipment.orderId().equals(orderId)) {
            throw OrderErrors.wrongOrder;
        }
    }

    @Apply
    Shipment remove(Shipment shipment) {
        return null;
    }

    @Apply
    Order count(Order order) {
        return new Order(order.orderId(), order.completed() + 1, order.closed());
    }
}
```

Here `Shipment` has `@EntityId ShipmentId shipmentId` and `@Parent OrderId orderId`; `Order` has
`@EntityId OrderId orderId`, `int completed` and `boolean closed`. Both ID classes extend `Id<T>` for their Model.
`OrderErrors.wrongOrder` is another error constant. A separate rule, such as the final count check above, can refuse
both changes together. Returning `null` performs a logical deletion; physical erasure is a different task in
`/docs/sdk/guides/erase-personal-data`.

## Change a variable group of Models

Read the group through an injected `Graph` and return the changed values. Do not use search results as write targets.

```java
public record IncrementShipments(OrderId orderId) {
    @Apply
    List<Shipment> apply(Graph<Order> order) {
        return order.childModels(Shipment.class).stream()
                .map(s -> new Shipment(s.shipmentId(), s.orderId(), s.quantity() + 1))
                .toList();
    }
}
```

This example adds an integer `quantity` field to `Shipment`. Each child read through the Graph retains its own
revision for the commit check. An identity that was not read is treated as a new Model: it may be created, but an
existing Model with that ID is not overwritten. If another command changes the read state, the conflict policy
applies; see `/docs/sdk/deep-dives/concurrent-commands`.

A returned Model can also have its own methods for this payload. Its rules check the previous value, its `@Apply`
receives the returned value, and its final-state rules check the result. For these dynamically selected Models,
their own `@InterceptApply` does not run, and their `@Apply` cannot inject other Models. Keep the command's change
and the Model's shared change distinct so the same adjustment is not made twice.

Every collection element must be a non-null Model with a distinct ID. A collection of values cannot express a
delete with a `null` element; use a command with a singular `@Apply` returning `null`. Several such commands can be
the parts returned by an interceptor.

## Rules inherited from a parent

A rule on a Model with `@AssertLegal(cascade = true)` also guards changes below it. An ordinary rule does not.
See `/docs/sdk/manuals/assert-legal` for the declaration and `/docs/sdk/manuals/parent` for the relationship.

- A rule's payload parameter or `allowedClasses` selects the commands it guards, including changes to the parent
  itself. A no-argument rule without that filter covers every change in its scope.
- Moving a child checks both its old and its new parent. Deleting or detaching it does not escape the old rule.
- A parent that does not exist has no instance rule to run. Use `@Parent(required = true)` when it must exist.
- `@Parent(validateAncestors = false)` stops inheritance through that relation for the child and its descendants.
  Other parent routes still apply. This is separate from deletion ownership and search propagation.
- `@Apply(ancestorValidation = AncestorValidation.DISABLED)` exempts that change from inherited rules. It does not
  disable the command's rules or the changed Model's own rules.

Put shared rules on the Model and keep them free of side effects. Do not depend on an external call, search or query
being part of the Model commit. All applications that write this domain need the rules; the Runtime does not execute
application Java code.

## Command ownership and further detail

Keep one application responsible for each command. A reader that also registers its automatic Model commands can
become another writer. `fluxzero.model.automaticHandling=DISABLED` (`FLUXZERO_MODEL_AUTOMATIC_HANDLING`) switches off
automatic handling for an application; check for explicit overrides on Models or applies. See
`/docs/sdk/manuals/local-handling` for local versus tracked handling.

Alias selection belongs in `/docs/sdk/manuals/ids`. Recursive rules are in `/docs/sdk/manuals/assert-legal`;
replacement and publication choices are in `/docs/sdk/entities/intercept-apply`. The Javadoc of `Apply`,
`AssertLegal` and `InterceptApply` describes their exact phase, collection and override contracts.
