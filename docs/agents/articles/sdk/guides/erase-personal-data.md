# Erase personal data

This guide shows how to remove the personal data of one person for good, for example when a customer asks for
it. Use it when a Model holds personal data, such as a name and an email address, that must be gone after such a
request: from the Model, from search and from the messages in the log.

Two things do it. `@ProtectData` keeps the personal data out of the stored messages, and deleting the Model
removes the Model together with the protected values of its events. It works the same for every kind of Model
persistence. The example is a customer.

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

When part of the details may stay, annotate the fields inside instead of the type. The field of the command
keeps its annotation:

```java
public record CustomerDetails(@ProtectData String name, @ProtectData String email, String plan) {
}
```

## 2. Delete the Model on request

```java
public record EraseCustomer(@NotNull CustomerId customerId) {
}

@Component
public class CustomerErasure {
    @HandleCommand
    void handle(EraseCustomer command) {
        Fluxzero.get().modelRepository().deleteModel(command.customerId(), ModelDeletionCascade.NONE).join();
    }
}
```

| Afterwards | |
| --- | --- |
| `Fluxzero.loadModel(customerId)` | Gives an empty Model |
| `Fluxzero.search(Customer.class)` | Does not find the customer |
| A handler that gets `RegisterCustomer` or `UpdateCustomer` later, such as in a replay | Gets `details` as `null` |
| The messages in the log | Stay, without the personal data |

With protected fields inside the details, those fields are `null` and the other fields, such as `plan`, are
still there.

A second `EraseCustomer`, or one for a customer that never existed, does nothing and gives no error.

## Test it

```java
TestFixture.create(new CustomerErasure())
        .givenCommands("/customers/register.json", "/customers/erase.json")
        .whenQuery(new GetCustomer(customerId))
        .expectNoResult();

TestFixture.create(new CustomerErasure())
        .withProperty("fluxzero.test.restoreProtectedData", "false")
        .whenCommand("/customers/register.json")
        .expectEvents("/customers/register-redacted.json");
```

`GetCustomer` is the application's query for one customer. The second test shows what is stored: the event
without the details. The redacted fixture has the same customer ID and no `details` field.

## Keep in mind

- **The ID cannot be used again.** A command that creates a Model with the ID of a deleted one fails with
  `IllegalStateException`. Give a customer who comes back a new ID.
- **Handlers of the events get `null` later.** A handler that may run again after the erasure, such as in a
  replay, must accept an event without details.
- **Copies are not erased.** Personal data that a handler put in another Model, in a document of its own, in
  another message without `@ProtectData` or in a log line stays there. Delete those as well, or do not copy.
- **A value that another Model also uses stays** until that Model is deleted too.
- **With an older defaults version nothing is erased.** Deleting the Model then removes the Model and leaves the
  protected values. Set `fluxzero.protectedData.manageLifecycle` and `fluxzero.protectedData.dropOnModelDeletion`
  to `true` to get it without raising the version. Values that were stored before that are not erased.
- **Roll out in two steps.** Bring every instance of the application to the new SDK first, and raise the defaults
  version after that. An instance with an older SDK stores events whose values are not erased later.

## See also

- `/docs/sdk/manuals/protected-data` — what `@ProtectData` stores, and `@DropProtectedData` for a value that
  must be gone right after its use, such as a card number.
- `/docs/sdk/manuals/model` — Models and the details value.
