# Erase a Model and its personal data

Personal data is in two places: in the messages that brought it, which stay in the message log, and in the Model
that keeps it. To erase a person, keep the values out of the log from the start, and delete the Model when the
person asks.

## 1. Protect every personal field, and drop the value

```java
public record RegisterCustomer(@NotNull CustomerId customerId,
                               @ProtectData @NotBlank String name, @ProtectData @Email String email) {
    @Apply
    Customer apply() {
        return new Customer(customerId, name, email);
    }
}

public class PersonalData {
    @HandleEvent
    @DropProtectedData
    void handle(RegisterCustomer event) {
    }

    @HandleEvent
    @DropProtectedData
    void handle(ChangeCustomerEmail event) {
    }
}
```

- `@ProtectData` stores the value apart from the message: the message in the log has `null` there.
- `@DropProtectedData` throws the stored value away when the handler gets the event. After that only the Model
  has it. The handler needs no body. Give every message with a protected field such a handler.
- Without the dropping handler the value stays stored, and every later handler of the event gets it, also after
  the Model is deleted.
- A handler that needs the value, such as one that sends a welcome mail, is the one that drops it. A handler that
  runs after it gets `null`; let it read the Model instead.

## 2. Store the Model as a document

```java
@Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
public record Customer(@EntityId CustomerId customerId, String name, String email) {
}
```

The Model is now loaded from its stored document. Without `persistence = ModelPersistence.DOCUMENT` it is rebuilt
from its events, and those have `null` since the drop: the name and the email would be lost the next time the
Model is loaded.

## 3. Erase on request

```java
@RequiresRole(Role.MANAGER)
public record EraseCustomer(@NotNull CustomerId customerId) {
}

public class CustomerErasure {
    @HandleCommand
    void handle(EraseCustomer command) {
        Fluxzero.get().modelRepository().deleteModel(command.customerId(), ModelDeletionCascade.NONE).join();
    }
}
```

- `deleteModel` removes the Model, its search document and its history. It cannot be undone.
- The events stay in the log, with the ID and with `null` in the protected fields. So protect every field that
  says who the person is, and do not put personal data in an ID.
- The ID cannot be used again: a new Model with it fails with `Model '…' was hard-deleted and cannot be recreated`.
- Erasing twice, or erasing an unknown ID, is not an error.
- This is not the normal way to remove a Model. An `@Apply` that returns `null` removes it and keeps its history;
  see `/docs/sdk/manuals/apply`.

## 4. Child Models

`ModelDeletionCascade.NONE` leaves Models with a `@Parent` field to this Model as they are. To erase them too, make
a plan and run it:

```java
ModelRepository models = Fluxzero.get().modelRepository();
ModelDeletionPlan plan = models.planDeletion(command.customerId(), ModelDeletionCascade.DESCENDANTS);
models.deleteModel(plan).join();
```

`ModelDeletionCascade.DESCENDANTS` without a plan fails. The plan says how many Models it will erase.

## 5. Tests

```java
fixture.givenCommands(new RegisterCustomer(customerId, "Ann", "ann@example.com"), new EraseCustomer(customerId))
        .whenQuery(new GetCustomer(customerId))
        .expectNoResult();

fixture.withProperty("fluxzero.test.restoreProtectedData", "false")
        .whenCommand(new RegisterCustomer(customerId, "Ann", "ann@example.com"))
        .expectEvents(new RegisterCustomer(customerId, null, null));
```

The second test shows the event as it is stored. Without the property the fixture compares with the values.

## What this does not erase

Only the protected field and the Model are covered. A copy that the application made is still there: a value in
another Model, in a document, in another message without `@ProtectData`, in a log line or in another system. Erase
those in the same command handler, or do not make the copy.

Protected fields: `/docs/sdk/manuals/protected-data`. Models: `/docs/sdk/manuals/model`. The full rules of
deletion: `/docs/sdk/models/migration`.
