# Errors

`io.fluxzero.sdk.tracking.handling.IllegalCommandException`, `io.fluxzero.sdk.tracking.handling.HandleError`

## Purpose

There are two kinds of errors. A functional error is an answer: the sender asked for something that is not
allowed, and gets told why. A technical error is a fault: something broke that the sender cannot do anything
about. The application only writes the first kind, in the rules. Fluxzero handles the rest; code that catches,
wraps or logs errors is rarely needed.

| Kind | Examples | What the sender gets |
| --- | --- | --- |
| Functional | `IllegalCommandException` from a rule, `ValidationException`, `UnauthorizedException`, `UnauthenticatedException` | The error with its message |
| Technical | Any other exception | A `TechnicalException` without the details |

## A functional error

```java
public interface OrderErrors {
    IllegalCommandException alreadyPaid = new IllegalCommandException("The order is already paid"),
            notYourOrder = new IllegalCommandException("This is not your order");
}

public record CancelOrder(@NotNull OrderId orderId) {
    @AssertLegal
    void assertNotPaid(Order order) {
        if (order.status() == OrderStatus.PAID) {
            throw OrderErrors.alreadyPaid;
        }
    }
}
```

The errors of a feature are constants in one interface. A rule throws one; a test expects the same constant:
`expectExceptionalResult(OrderErrors.alreadyPaid)`. The message is for the user, so it says what is wrong in the
words of the business.

Some functional errors come without code: a missing Model gives `Not found`, an ID that is in use gives an error
that says so, a broken constraint gives a `ValidationException`.

## React to a failure

```java
@Component
public class EmailFailures {
    @HandleError
    void handle(Throwable error, @Trigger SendEmail command) {
        Fluxzero.sendAndForgetCommand(new ReportUndeliveredEmail(command.email()));
    }
}
```

An `@HandleError` method is called when a handler failed. `@Trigger` gives the message that failed, and its type
limits the method to failures of that message. The method may also take only the trigger, or only the error.

## Edge cases

- **The type of the error.** A technical error arrives as a `TechnicalException`, so a parameter of the original
  type, such as `IllegalStateException`, does not match. Take `Throwable`. A functional error arrives with its own
  type.
- **A technical error in a test.** `TestFixture.create` gives the sender the original exception, so
  `expectExceptionalResult(IllegalStateException.class)` passes there. In the application, and with
  `TestFixture.createAsync`, the sender gets a `TechnicalException`.
- **A failing event handler.** The command that caused the event has already succeeded and stays so; other
  handlers still get the event. In a test the failure shows with `expectError`.
- **A failing command inside a handler.** `Fluxzero.sendCommandAndWait` throws the error of that command. Let it
  through unless the handler has something useful to do with it.
- **Retries.** What a consumer does after an error, such as retrying or stopping, is set on the `@Consumer`; see
  its Javadoc.

## Do not

| Do not | Use instead |
| --- | --- |
| Throw `IllegalStateException` or `RuntimeException` for a broken rule | An `IllegalCommandException` constant |
| Create the error where it is thrown, with a new text each time | One constant per error in the errors interface |
| Catch an error to log it and throw it again | Let it through; it is logged |
| Return `null`, `false` or a result object for a refusal | Throw the functional error |
| Put technical details in a functional message | A message for the user |
| Check for a missing Model by hand | A Model parameter: the missing Model gives `Not found` |
| Test the text of a message | Expect the constant |

## Types

```java
import io.fluxzero.sdk.tracking.handling.HandleError;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.Trigger;
```

## More

Correcting after a failure is in `/docs/sdk/handlers/error-corrections`. The Javadoc of `HandleError`, `Trigger`
and `Consumer` gives the options.
