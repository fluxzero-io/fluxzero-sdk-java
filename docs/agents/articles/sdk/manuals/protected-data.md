# Keep sensitive values out of the message log

`io.fluxzero.sdk.publishing.dataprotection.ProtectData`

## Purpose

Every message is stored in the message log and stays there. A value that may not stay, such as a card number or
a password, must not be part of what is stored. `@ProtectData` on the field stores the value apart from the
message: the message in the log has `null` there, and a handler still gets the value. The value can then be
thrown away while the message stays.

## A protected field

```java
public record PayOrder(@NotNull OrderId orderId, @ProtectData @NotBlank String cardNumber) {
}

public class Payments {
    @HandleCommand
    @DropProtectedData
    void handle(PayOrder command) {
        String reference = Fluxzero.sendCommandAndWait(new ChargeCard(command.cardNumber()));
        Fluxzero.publishEvent(new OrderPaid(command.orderId(), reference));
    }
}
```

The handler gets the command with the card number in it. `@DropProtectedData` on the handler that uses the value
last throws the value away: after this handler it is gone for good.

| Part | What it does |
| --- | --- |
| `@ProtectData` on a field | Stores the value apart; the stored message has `null` |
| A handler of the message | Gets the value back in the field |
| `@DropProtectedData` on a handler method | Deletes the value when this handler gets the message |

## What a Model keeps

```java
public class Cards {
    @HandleCommand
    @DropProtectedData
    void handle(RegisterCard command) {
        String number = command.cardNumber();
        Fluxzero.sendCommandAndWait(new AddCard(command.walletId(), number.substring(number.length() - 4)));
    }
}
```

`RegisterCard` carries the protected card number and has no `@Apply`. The handler takes from it what may stay,
here the last four digits, and sends that in the command that changes the Model. The Model and its events then
never hold the card number, and the Model does not change when the value is thrown away.

## Edge cases

- **The value is deleted before the handler runs.** With `@DropProtectedData` the value is gone also when the
  handler fails. A second attempt gets `null`: a consumer that tries again gets the value the first time and
  `null` every time after. Do not build a retry on getting the value again.
- **Another handler of the same message.** A handler that runs after the dropping handler gets `null`.
- **A protected field in a command with `@Apply`.** `@Apply` gets the value and the stored event has `null`.
  But `@Apply` runs again when the Model is loaded, and after the value is thrown away it gets `null` then: what
  the Model took from the value is lost. So take what may stay in a handler, as above, and not in `@Apply`.
- **What is copied is not protected.** A value that `@Apply` puts in the Model, that a handler puts in another
  message, a document or a log line, is stored there as it is. Only the annotated field is protected.
- **A field inside a field.** Every step of the path needs `@ProtectData`: the field that holds the value object
  and the field inside it.
- **In a test.** `expectEvents` sees the stored shape: the protected field is `null`.

## Do not

| Do not | Use instead |
| --- | --- |
| Put a sensitive value in a payload without `@ProtectData` | `@ProtectData` on the field |
| Keep the raw value in a Model | What may stay, such as the last four digits or a reference of the other party |
| Put `@DropProtectedData` on every handler | Only on the handler that uses the value last |
| Pass the value on in an event or another command without protection | `@ProtectData` there too, or pass a reference |
| Encrypt the value yourself and store that in the message | `@ProtectData` |
| Log the payload in the handler | Log the ID |

## Types

```java
import io.fluxzero.sdk.publishing.dataprotection.DropProtectedData;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
```

## More

`/docs/sdk/validation/protected-data` describes what happens when a value is missing, and erasing a Model with
its personal data is in `/docs/sdk/models/migration`.
