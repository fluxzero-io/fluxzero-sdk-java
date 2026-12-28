# Erase personal data

This guide shows how to remove the personal data of one person for good, for example when a customer asks for it. The
example is a customer with addresses.

Set `fluxzero.defaults.version` to `2026.12.20` or later first. If the application has an older version, see
`/docs/sdk/deep-dives/protected-data`.

## 1. Protect the personal data

Put `@ProtectData` on the details type, and on the field of every command that carries it:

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
```

Do the same for the Models below it. `@Parent` lets them go together with the customer:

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

If a part of the details may stay, or a command has a handler of its own, see `/docs/sdk/deep-dives/protected-data`.

## 2. Delete the Model and its descendants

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

The customer and every Model below it are deleted, with the protected values of their messages. If a child must stay,
see `/docs/sdk/deep-dives/protected-data`.

## 3. Delete the copies

Look for every other place where a handler puts the personal data, and delete it there as well in the same handler:

- a Model that only names the customer, without `@Parent`;
- a document in a collection of your own; see `/docs/sdk/manuals/documents`;
- another system.

Do not write personal data to the log of the application. That cannot be undone here.

## 4. Check the handlers

A replay gives a handler the old messages without the personal data: `details` is `null`. Let every handler of
`RegisterCustomer` accept that.

## 5. Test the erasure

```java
final TestFixture fixture = TestFixture.create(new CustomerErasure())
        .givenCommands("/customers/register-customer.json", "/customers/add-address.json",
                       "/customers/erase-customer.json");

@Test
void theCustomerIsGone() {
    fixture.whenQuery(new GetCustomer(new CustomerId("c1")))
            .expectNoResult();
}

@Test
void theAddressIsGone() {
    fixture.whenQuery(new GetAddress(new AddressId("a1")))
            .expectNoResult();
}
```

## See also

- `/docs/sdk/manuals/protected-data`: `@ProtectData`, and a value that must be gone right after its use.
- `/docs/sdk/deep-dives/protected-data`: what is gone and what stays, and the less common cases.
- `/docs/sdk/manuals/parent`: Models below another Model.
