# TestFixture

`io.fluxzero.sdk.test.TestFixture`

## Purpose

`TestFixture` runs the application in a test without a server. A test says what happened before, what happens now,
and what is expected: given, when, then. It goes through the same paths as a real sender, so a test proves what a
user of the application gets.

Every business rule gets a test for the case that it refuses and for the case that it passes.

## A test

```java
class OrderTest {
    final TestFixture fixture = TestFixture.create();

    @Test
    void anOrderCanBePaid() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenCommand(new MarkOrderPaid(orderId))
                .expectEvents(MarkOrderPaid.class);
    }

    @Test
    void aCancelledOrderCannotBePaid() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .givenCommands(new CancelOrder(orderId))
                .whenCommand(new MarkOrderPaid(orderId))
                .expectExceptionalResult(OrderErrors.cancelled);
    }
}
```

Commands and queries that handle themselves need nothing more. Handler classes are given to the fixture:
`TestFixture.create(new OrderNotifier(), new ShippingRates())`.

A payload is a JSON file on the test classpath or an object. Use a file for anything with more than a few fields:

```json
{
  "@class": "PlaceOrder",
  "orderId": "o1",
  "details": {
    "address": "Main St 1"
  }
}
```

A second file takes the first one and changes what differs:
`{"@extends": "/ordering/place-order.json", "orderId": "o2"}`. More about the files is in
`/docs/sdk/testing/json-fixtures`.

## Given

| Before the test | Use |
| --- | --- |
| Commands were sent | `givenCommands(a, b)`, `givenCommandsByUser(user, a, b)` |
| Time went by | `givenElapsedTime(Duration)`, `givenTimeAdvancedTo(Instant)` |
| Something else was done | `given(fluxzero -> ...)`, with any call on `Fluxzero` |
| The clock is fixed | `atFixedTime(Instant)` |

Bring a Model into a state with the commands that lead to it, never by putting the Model in place.

## When

| What happens | Use |
| --- | --- |
| A command | `whenCommand(command)`, `whenCommandByUser(user, command)` |
| A query | `whenQuery(query)`, `whenQueryByUser(user, query)` |
| A fact from outside | `whenEvent(event)` |
| Time goes by | `whenTimeElapses(Duration)`, `whenTimeAdvancesTo(Instant)` |
| A call with a result | `whenApplying(fluxzero -> Fluxzero.queryAndWait(new GetOrder(orderId)).status())` |
| A call without a result | `whenExecuting(fluxzero -> ...)` |
| A web request | `whenGet(path)`, `whenPost(path, body)` and the other methods; see `/docs/sdk/testing/http` |

## Then

| Expect | Use |
| --- | --- |
| No error | `expectNoErrors()` |
| A refusal | `expectExceptionalResult(OrderErrors.cancelled)`, or a class such as `ValidationException.class` |
| A result | `expectResult(value)`, `expectResult("/ordering/order.json")`, `expectResult(r -> r.size() == 1)`, `expectNoResult()` |
| A Model changed | `expectEvents(MarkOrderPaid.class)` or `expectEvents(new MarkOrderPaid(orderId))`; the payload of an applied command is the event |
| Nothing changed | `expectNoEvents()` |
| Exactly these events | `expectOnlyEvents(...)` |
| A handler sent a command | `expectCommands(...)`, `expectNoCommands()` |
| A command was scheduled | `expectScheduledCommands(new MarkOrderPaid(orderId))` |
| Something else | `expectThat(fluxzero -> ...)`, `expectTrue(fluxzero -> ...)` |

An expected message is an object, a class, a JSON file or a predicate. Expectations can be chained, and
`andThen()` starts the next step of the same test with everything that happened still in place.

## The state after a change

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenCommand(new MarkOrderPaid(orderId))
        .expectNoErrors()
        .andThen()
        .whenQuery(new GetOrder(orderId))
        .expectResult(order -> order.status() == OrderStatus.PAID);
```

A test checks state the way a user sees it: through a query. It does not load the Model or read the store.

## Something that happens later

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenTimeElapses(Duration.ofMinutes(30))
        .expectEvents(CancelOrder.class);
```

Time in a test only moves when the test moves it. A schedule that is due runs when time passes it.

## Edge cases

- **An applied command as event.** A handler of an applied command is tested by sending the command with
  `whenCommand`, not by giving the command to `whenEvent`: a handler that takes the Model as parameter is not
  called for it.
- **A handler that takes a Model for another event.** `TestFixture.create` does not call an `@HandleEvent` method
  with a Model parameter for an event that is not an applied command. It is skipped without an error.
  `TestFixture.createAsync` does call it.
- **An unexpected exception.** When a handler throws where no error was expected, the failure only says that an
  unexpected exception occurred, and the trace shows the handler as `returned null`. The exception itself is the
  cause of the assertion error.
- **A message without a sender.** A `when` or `given` without `ByUser` sends as the system user. To test what
  happens without a user, switch to the user provider of the application and pass no user:
  `fixture.withProductionUserProvider().whenCommandByUser((User) null, command)`. A `Sender` or `UserId`
  parameter is then `null`.
- **Types in JSON.** The short name in `@class` works because the application registers its types with
  `@RegisterType`, as the starter application does. Without that registration, give the full class name, such as
  `com.example.shop.ordering.api.PlaceOrder`. When two types have the same short name, add the last part of the
  package: `ordering.api.PlaceOrder`.
- **Synchronous and asynchronous.** `TestFixture.create` runs every handler in the thread of the test.
  `TestFixture.createAsync` runs them as the application does, each consumer in its own thread; use it for
  behaviour that depends on that.

## Do not

| Do not | Use instead |
| --- | --- |
| Check the stored state of a Model | A query after the change |
| Put a Model in place for a test | The commands that lead to that state |
| Test a rule only for the case that it refuses | Also the case that it passes |
| Expect an error by its message text | The error constant, such as `OrderErrors.cancelled` |
| Wait or sleep for something that happens later | `whenTimeElapses` |
| Build a large payload in Java | A JSON file |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import org.junit.jupiter.api.Test;
```

## More

The Javadoc of `Given`, `When` and `Then` lists every method, among them documents, schedules, web requests,
metrics and custom topics. The testing articles under `/docs/sdk/testing` go deeper into web, sockets and longer
scenarios.
