# Erase personal data

This guide shows how to remove the personal data of one person for good, for example when a customer asks for
it. Use it when a Model holds personal data, such as a name and an email address, that must be gone after such a
request: from the Model, from search and from the messages in the log.

Two things do it. `@ProtectData` keeps the personal data out of the stored messages, and deleting the Model
removes the Model together with the protected values of its events. The Models below it, its children through
`@Parent`, go in the same way. It works the same for every kind of Model persistence. The example is a customer
with addresses.

It needs `fluxzero.defaults.version` at `2026.12.20` or later; see [Keep in mind](#keep-in-mind).

## 1. Protect the personal data

```java
@ProtectData
public record CustomerDetails(@NotBlank String name, @NotBlank @Email String email) {
}

@Model(searchable = true)
public record Customer(@EntityId CustomerId customerId, CustomerDetails details) {
}

public record RegisterCustomer(@NotNull CustomerId customerId, @ProtectData @NotNull @Valid CustomerDetails details) {
    @Apply
    Customer apply() {
        return new Customer(customerId, details);
    }
}

public record UpdateCustomer(@NotNull CustomerId customerId, @ProtectData @NotNull @Valid CustomerDetails details) {
    @Apply
    Customer apply(Customer customer) {
        return new Customer(customerId, details);
    }
}
```

The annotation is needed in two places: on the details type, so that the value is stored apart as a whole, and on
the field of every command that carries it. A field without it is stored in the message as it is.

A command with `@Apply` and its event share the one stored value. It stays as long as the Model needs it and is
erased with the Model. A command whose `@Apply` changes nothing loses the value once it is handled.

When part of the details may stay, annotate the fields inside instead of the type. The field of the command
keeps its annotation:

```java
public record CustomerDetails(@ProtectData String name, @ProtectData String email, String plan) {
}
```

Personal data in a Model below the customer is protected the same way. `@Parent` says that the address belongs
to the customer, so that it goes with the customer in step 2:

```java
@Model
public record Address(@EntityId AddressId addressId, @Parent CustomerId customerId, String street) {
}

public record AddAddress(@NotNull AddressId addressId, @NotNull CustomerId customerId,
                         @ProtectData @NotBlank String street) {
    @Apply
    Address apply() {
        return new Address(addressId, customerId, street);
    }
}
```

## 2. Delete the Model and the Models below it on request

```java
public record EraseCustomer(@NotNull CustomerId customerId) {
}

@Component
public class CustomerErasure {
    @HandleCommand
    void handle(EraseCustomer command) {
        var models = Fluxzero.get().modelRepository();
        var plan = models.planDeletion(command.customerId(), ModelDeletionCascade.DESCENDANTS);
        models.deleteModel(plan).join();
    }
}
```

`planDeletion` collects the customer and every Model below it, at any depth, and changes nothing.
`deleteModel(plan)` deletes what the plan holds, with the protected values of all those Models. The plan tells
what goes: `plan.getModelCount()` and `plan.getSampleModelIds()`.

`deleteModel(customerId, ModelDeletionCascade.NONE)` deletes one Model in one call, without a plan. Use it only
for a Model that has no children: the children of a Model that is deleted this way stay, with their protected
values. `DESCENDANTS` without a plan is refused.

| Afterwards | |
| --- | --- |
| `Fluxzero.loadModel(customerId)`, and the same for an address | Gives an empty Model |
| `Fluxzero.search(Customer.class)` | Does not find the customer |
| A handler that gets `RegisterCustomer`, `UpdateCustomer` or `AddAddress` later, such as in a replay | Gets `details` or `street` as `null` |
| The messages in the log | Stay, without the personal data |
| A Model that only names the customer, such as an order with a `customerId` field without `@Parent` | Still exists, with all it holds |

A Model that only names the customer is not below it. When it must go too, put `@Parent` on that field, or delete
it by its own ID in the same handler. When it must stay, such as an order in the bookkeeping, keep personal data
out of it.

With protected fields inside the details, those fields are `null` and the other fields, such as `plan`, are
still there.

A second `EraseCustomer`, or one for a customer that never existed, does nothing and gives no error.

## Test it

```java
TestFixture.create(new CustomerErasure())
        .givenCommands(new RegisterCustomer(customerId, details),
                       new AddAddress(addressId, customerId, "Main Street 1"), new EraseCustomer(customerId))
        .whenQuery(new GetCustomer(customerId))
        .expectNoResult();

TestFixture.create(new CustomerErasure())
        .givenCommands(new RegisterCustomer(customerId, details),
                       new AddAddress(addressId, customerId, "Main Street 1"), new EraseCustomer(customerId))
        .whenApplying(fz -> Fluxzero.loadModel(addressId).get())
        .expectNoResult();
```

`GetCustomer` is the application's query for one customer. An expectation such as `expectEvents` compares an
event with its details, as a handler gets it; `fluxzero.test.restoreProtectedData=false` on the fixture compares
what is stored instead, with `null`.

## Keep in mind

- **The ID cannot be used again.** A command that creates a Model with the ID of a deleted one fails with
  `IllegalStateException`. Give a customer who comes back a new ID.
- **Handlers of the events get `null` later.** A handler that may run again after the erasure, such as in a
  replay, must accept an event without details.
- **A command with a handler of its own keeps its value.** When a `@HandleCommand` method handles the command,
  the command has a stored value of its own, apart from the event that the handler applies. Deleting the Model
  erases the value of the event and leaves the one of the command. Put `@DropProtectedData` on that handler: the
  value of the command is gone when the handler ends, and the Model keeps the value of its event.
- **Copies are not erased.** Personal data that a handler put in another Model, in a document of its own, in
  another message without `@ProtectData` or in a log line stays there. Delete those as well, or do not copy.
- **Adding `@ProtectData` later does not clean up.** A message that was stored while the field had no annotation
  holds the value itself, and deleting the Model leaves that message as it is.
- **The plan takes every child**, also one with `@Parent(deleteOnParentDeletion = false)`. To keep a child, first
  send a command that sets its `@Parent` field to `null`; a plan made after that does not hold it. Or delete the
  customer without a plan, with `ModelDeletionCascade.NONE`: all children stay, so delete each child that must go too.
- **A value that another Model also uses stays** until that Model is deleted too.
- **With an older defaults version protected data is not erased.** Deleting then removes the Models and leaves
  the protected values. Set `fluxzero.protectedData.manageLifecycle` and
  `fluxzero.protectedData.dropOnModelDeletion` to `true` to get it without raising the version. Values that were
  stored before that are not erased.

## See also

- `/docs/sdk/manuals/protected-data` — what `@ProtectData` stores, and `@DropProtectedData` for a value that
  must be gone right after its use, such as a card number.
- `/docs/sdk/manuals/model` — Models and the details value.
- `/docs/sdk/manuals/parent` — `@Parent`, which puts a Model below another.
