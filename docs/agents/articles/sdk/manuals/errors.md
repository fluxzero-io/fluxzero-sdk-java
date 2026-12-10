# Errors

`io.fluxzero.sdk.tracking.handling.IllegalCommandException`, `io.fluxzero.sdk.tracking.handling.HandleError`

## Purpose

There are two kinds of errors. A functional error is an answer: the sender asked for something that is not
allowed, and gets told why. A technical error is a fault: something broke that the sender cannot do anything
about. The application only writes the first kind, in the rules. Fluxzero handles the rest; code that catches,
wraps or logs errors is rarely needed.

| Kind | Examples | What the sender gets |
| --- | --- | --- |
| Functional | `IllegalCommandException` from a rule, `NotFoundException` for a missing Model, `ValidationException`, `UnauthorizedException`, `UnauthenticatedException` | The error with its message |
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
words of the business. It needs no IDs or other details to find out later what it was about: Fluxzero links every
error to the message that caused it, so an error can be traced back without them.

Some functional errors come without code: a missing Model gives `Not found` (a `NotFoundException`, which is an
`IllegalCommandException`, from `fluxzero.defaults.version=2026.12.10`), an ID that is in use gives an error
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
limits the method to failures of that message.

Always take the error as a parameter too. The error log holds more than exceptions: an application that reports
its log output to Fluxzero, as the starter application does, also gets an entry for the logged error. A method
with only the trigger is called for both, so twice for one failure. A `Throwable` parameter limits it to the
exception.

## Repair failures afterwards

Every failure is kept in the error log together with the message that caused it. An `@HandleError` method is
therefore more than a reaction at the moment itself: it is a way to repair what went wrong earlier. After a bug is
fixed, a handler that reads the error log from before the bug gets every message that failed, and can offer it
again:

```java
@Component
@Consumer(name = "retry-failed-emails", minIndex = 0)
public class RetryFailedEmails {
    @HandleError
    void handle(Throwable error, @Trigger SendEmail command) {
        Fluxzero.sendAndForgetCommand(command);
    }
}
```

This works for any message and any failure, without a queue that was set up in advance. `minIndex` says from where
in the log the consumer starts; without it a new consumer only gets new failures. A message that fails again
comes back to this handler, so offer it again only when the cause is fixed. Remove the handler when the repair is
done, and make sure that handling a message twice does no harm.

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
- **What leaves the application.** A web caller gets the message of a functional error, and for a technical error
  only that something went wrong; see `/docs/sdk/manuals/web`.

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
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleError;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.Trigger;
```

## More

Correcting after a failure is in `/docs/sdk/handlers/error-corrections`. The Javadoc of `HandleError`, `Trigger`
and `Consumer` gives the options.
