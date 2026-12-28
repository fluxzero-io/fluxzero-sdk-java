# Protected data

`io.fluxzero.sdk.publishing.dataprotection.ProtectData`

## Purpose

Every message is stored in the message log and stays there. A value that may not stay, such as a card number or
a password, must not be part of what is stored. `@ProtectData` on the field stores the value apart from the
message: the message in the log has `null` there, and a handler still gets the value. The value can then be
thrown away while the message stays.

## Protect a field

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

## Protected values in a Model

```java
public record RegisterCard(@NotNull WalletId walletId, @ProtectData @NotBlank String cardNumber) {
    @InterceptApply(input = InterceptedInput.PUBLISH)
    CardSummaryAdded summary() {
        return new CardSummaryAdded(walletId, cardNumber.substring(cardNumber.length() - 4));
    }
}

public record CardSummaryAdded(WalletId walletId, String lastFour) {
    @Apply
    Wallet apply() {
        return new Wallet(walletId, lastFour);
    }
}

public class CardVerification {
    @HandleEvent
    @DropProtectedData
    void handle(RegisterCard event) {
        Fluxzero.sendCommandAndWait(new VerifyCard(event.walletId(), event.cardNumber()));
    }
}
```

`@InterceptApply` replaces the command with an event that holds what may stay, here the last four digits, and
`input = InterceptedInput.PUBLISH` publishes the command as well, without storing it. The Model takes its state
only from the summary, so nothing of the Model depends on the protected value. The handler of `RegisterCard` gets
the card number and throws it away. The Model is the same when it is loaded afterwards.

## Edge cases

- **The value is gone after the first attempt.** With `@DropProtectedData` the handler has the value while it
  runs, and the value is deleted when the handler ends, also when it fails. A second attempt gets `null`. Do not
  build a retry on getting the value again.
- **What else removes the value.** From defaults version `2026.12.20` two things do. Deleting a Model for good
  removes the protected values of its events; see `/docs/sdk/guides/erase-personal-data`. And a command with
  `@Apply` that changes nothing loses its protected values once it is handled: no event keeps them. Nothing else
  does. So a value that must be gone right after its use, such as a card number, always has a dropping handler:
  the one that uses it.
- **Another handler of the same message.** A handler that runs after the dropping handler gets `null`.
- **A protected field in a command with `@Apply`.** `@Apply` gets the value and the stored event has `null`.
  But `@Apply` runs again when the Model is loaded, and after the value is thrown away it gets `null` then: what
  the Model took from the value is lost. So for a value that a handler drops, put what may stay in an event of
  its own, as above, and do not use the protected field in `@Apply`. Personal data that stays as long as the
  Model and goes with it is another case: there `@Apply` uses the field, and the value is erased by deleting
  the Model.
- **What is copied is not protected.** A value that `@Apply` puts in the Model, that a handler puts in another
  message, a document or a log line, is stored there as it is. Only the annotated field is protected.
- **A field that holds a value object.** `@ProtectData` on such a field alone protects nothing. Put it also on
  the type of the value object, to store the whole value apart, or on the fields inside it that are sensitive.
  Every step of the path needs the annotation.
- **In a test.** `expectEvents` and the other expectations compare the protected field with its value, as a
  handler gets it. `fluxzero.test.restoreProtectedData=false` on the fixture compares the stored shape instead,
  with `null`.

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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import io.fluxzero.sdk.publishing.dataprotection.DropProtectedData;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
```

## More

`/docs/sdk/validation/protected-data` describes what happens when a value is missing, and erasing a Model with
its personal data is in `/docs/sdk/guides/erase-personal-data`. What a deletion erases and what it leaves is in
`/docs/sdk/deep-dives/protected-data`.
