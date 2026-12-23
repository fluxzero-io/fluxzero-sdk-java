# TestFixture in depth

`io.fluxzero.sdk.test.TestFixture`, `io.fluxzero.sdk.test.Given`, `io.fluxzero.sdk.test.Then`

## Purpose

This article has the less common forms of a test. Start with `/docs/sdk/manuals/test-fixture`.

| Need | Use |
| --- | --- |
| Use a result in the next step | `getResult(OrderId.class)` and `andThen()` |
| Replace an outside system | A handler class in the test |
| Look at one field of a message | `.<MarkOrderPaid>expectEvent(event -> ...)` |
| Give a handler its bean or property | `withBean(bean)`, `withProperty(name, value)` |
| Run each consumer in its own thread | `TestFixture.createAsync()` |

## Use a result in the next step

```java
var placed = fixture.whenPost("/orders", "/ordering/order-details.json").expectNoErrors();
OrderId orderId = placed.getResult(OrderId.class);

placed.andThen()
        .whenQuery(new GetOrder(orderId))
        .expectResult(order -> order.status() == OrderStatus.AWAITING_PAYMENT);
```

`andThen()` starts a new step. Its expectations are only about the new `when`; the Models, the clock and the
schedules stay.

In a test `Fluxzero.generateId` gives `0`, `1`, `2` and so on, starting again for each fixture. Read the ID from the
result as above instead of writing `0` in the test: another generated ID before it changes the number.

`mapResult` takes a part of the result: `.mapResult(Order::status).expectResult(OrderStatus.PAID)`.

## Replace an outside system

An outside system is reached through a command, such as `CreatePspPayment`. Its handler makes the call. A test gives
another handler for that command:

```java
class PaymentTest {
    static class PspStub {
        @HandleCommand
        String handle(CreatePspPayment command) {
            return "psp-1";
        }
    }

    final TestFixture fixture = TestFixture.create(new PspStub());

    @Test
    void thePaymentIsCreatedAtTheProvider() {
        fixture.whenCommand("/payment/start-payment.json")
                .expectCommands("/payment/create-psp-payment.json")
                .expectResult("psp-1");
    }
}
```

Without a handler the application waits for an answer, and the test fails after a minute with a `TimeoutException`. To
test the handler that makes the call, give a stub for the web request; see `/docs/sdk/manuals/web-requests`.

## Look at one field or at the metadata

```java
fixture.whenCommand("/ordering/mark-order-paid.json")
        .<MarkOrderPaid>expectEvent(event -> event.orderId().equals(orderId));
```

- `expectNoEventsLike(CancelOrder.class)` fails only for that event. `expectNoEvents()` fails for every event.
- A `Message` as expectation also compares its metadata:
  `expectEvents(new Message(payload, Metadata.of("source", "import")))`.

## Beans and properties

```java
TestFixture.create(new RateHandler())
        .withBean((ExchangeRates) currency -> 1.1)
        .withProperty("order.limit", "100");
```

`withBean` fills parameters with `@Autowired` in handler methods. `withProperty` sets a property that the application
reads through `ApplicationProperties`.

## Errors

- **A handler of an event that fails.** The command still succeeds, so `expectEvents(...)` alone passes. Add
  `expectNoErrors()` to notice it, or `expectError(IllegalStateException.class)` when the test is about that failure.
- **A step in `given` that is refused.** The test stops with `Failed to execute given`. When the refusal is part of the
  story, call `ignoringErrors()` first.
- **Reading a failure.** The message names the exception, and the trace shows which handler `failed with` it. The
  exception itself is the cause of the assertion error.

## Synchronous or asynchronous

| | `TestFixture.create()` | `TestFixture.createAsync()` |
| --- | --- | --- |
| Handlers run | In the thread of the test | Per consumer in its own thread, as in the application |
| Several handler classes for one command | Only the first one answers | Each class gets the command |
| Several schedules in one jump of time | Each at its own time | The clock is already at the end |

Use `create()` unless the test is about consumers, threads or a handler that waits for another one.

## Do not

| Do not | Instead |
| --- | --- |
| Write generated IDs such as `0` in a test | The ID in the JSON file of the command, or `getResult` |
| Replace a handler of the application with a mock | The real handler; replace only the outside system |
| Use `ignoringErrors()` to make a test pass | Find the step that is refused |
| Put several steps in one `whenExecuting` | `given` for what came before, `andThen()` for what comes next |

## More

The Javadoc of `Given`, `When` and `Then` lists every method. JSON files are in `/docs/sdk/manuals/test-json`, and web
requests with a signed-in user in `/docs/sdk/testing/http-authentication`.
