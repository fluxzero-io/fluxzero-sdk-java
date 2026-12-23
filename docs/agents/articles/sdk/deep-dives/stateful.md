# @Stateful in depth

`io.fluxzero.sdk.tracking.handling.Stateful`, `io.fluxzero.sdk.tracking.handling.Association`

## Purpose

This article has the less common forms of a stateful handler. Start with `/docs/sdk/manuals/stateful`.

| Need | Use |
| --- | --- |
| One message names the identifier differently | `@Association("property")` on the handler method |
| The identifier is not in the payload | `@Association("field")` on a parameter |
| Split an instance, or give it another ID | A method that returns a collection, or an instance with the new ID |
| Parts of a process that handle messages themselves | `@Member` |
| Ask again until an outside system is ready | A `@HandleSchedule` method that returns a `Duration` |

## Which instance gets the message

By default a property of the message is compared with the field of the same name that has `@EntityId` or
`@Association`. When one message uses another name, name it on the method:

```java
@HandleEvent
@Association("externalCode")
PaymentProcess on(PspRefundReported event) {
    return null;
}
```

The value of `externalCode` is compared with the associated fields of the stored instances. When the value is not in
the payload, associate a parameter. This reaches the instance whose `userId` equals the ID of the sender:

```java
@HandleEvent
Onboarding on(CompleteProfile event, @Association("userId") Sender sender) {
    return withProfileCompleted(true);
}
```

On a Model parameter `@Association` selects the Model, as in a rule. It does not select the instance.

## What a method returns

| The method returns | The stored instance |
| --- | --- |
| An instance with the same ID | Is replaced |
| An instance with another ID | Is deleted; the new one is stored |
| A collection of instances | Each one is stored. The current one is deleted when it is not in the collection |
| `null`, from a method that returns the stateful type | Is deleted |
| Nothing (`void`), or another type such as `Duration` | Stays as it was |

## Parts that handle messages

A process can have parts that each follow their own messages. Put them in a `@Member` field. A part has an ID and
handler methods of its own, and is stored in the process.

```java
@Stateful
public record ReleaseProcess(@EntityId String releaseId, @Member List<Stage> stages) {
    @HandleEvent
    static ReleaseProcess on(ReleaseStarted event) {
        return new ReleaseProcess(event.releaseId(), List.of());
    }
}

public record Stage(@EntityId String stageId, boolean finished) {
    @HandleEvent
    static Stage on(StageAdded event) {
        return new Stage(event.stageId(), false);
    }

    @HandleEvent
    Stage on(StageFinished event) {
        return new Stage(stageId, true);
    }

    @HandleEvent
    Stage on(StageRemoved event) {
        return null;
    }
}
```

`StageAdded` has a `releaseId` and a `stageId`: the first finds the process, the second becomes the ID of the part.
`StageFinished` needs only the `stageId`. What a method of a part returns replaces that part; `null` removes it.

## Ask again until it is ready

A `@HandleSchedule` method that returns a `Duration` runs again after that time. `null` ends the repetition; the
instance stays, because the method does not return the stateful type.

```java
@Stateful
public record ExportProcess(@EntityId ExportId exportId) {
    @HandleEvent
    static ExportProcess on(RequestExport event) {
        Fluxzero.schedule(new CheckExport(event.exportId()), Duration.ofMinutes(1));
        return new ExportProcess(event.exportId());
    }

    @HandleSchedule
    Duration on(CheckExport schedule) {
        boolean ready = Fluxzero.queryAndWait(new IsExportReady(exportId));
        if (!ready) {
            return Duration.ofMinutes(1);
        }
        Fluxzero.sendCommandAndWait(new CompleteExport(exportId));
        return null;
    }

    @HandleEvent
    ExportProcess on(CompleteExport event) {
        return null;
    }
}
```

## Edge cases

- **Order of messages.** Messages with the same routing key are handled in order. Give all messages of one process the
  same key when their order matters; see `/docs/sdk/manuals/routing-key`.
- **Many changes in a row.** `@Stateful(commitInBatch = true)` stores the instances once per batch of messages
  instead of after each message. The next message in the batch still gets the latest state.

## Do not

| Do not | Instead |
| --- | --- |
| Use `@Member` for something with its own history or lifetime | A `@Model`, or a stateful handler of its own |
| Return a changed copy and a `Duration` from one method | They are different return types; schedule by hand and return the copy |

## More

The Javadoc of `Stateful` and `Association` has the exact contract. Repeating without a stateful handler is in
`/docs/sdk/deep-dives/scheduling`.
