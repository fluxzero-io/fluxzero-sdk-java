# Handlers in depth

`io.fluxzero.sdk.tracking.handling.HandleCommand`, `io.fluxzero.sdk.tracking.handling.HandleEvent`,
`io.fluxzero.common.Guarantee`

## Purpose

This article has the less common situations around handlers. Start with `/docs/sdk/manuals/handlers`.

| Need | Use |
| --- | --- |
| A handler that can safely run a second time | A command that leaves the Model unchanged, or a key for the other party |
| Several handler classes for the same command | One class that answers; the others are passive |
| Follow commands without answering them | `@HandleCommand(passive = true)` |
| A result that comes later | Return a `CompletableFuture` |
| Wait until a message is stored, or wait for less | A `Guarantee` when sending |

## A handler that runs a second time

After a crash in the middle of the work, or during a replay, a handler gets the same message again.

**The handler sends a command to a Model.** Let `@Apply` return the Model unchanged when the work was done before:

```java
public class RefundHandler {
    @HandleEvent
    void handle(PspRefundCompleted event) {
        Fluxzero.sendCommandAndWait(new MarkRefundPaid(event.refundId()));
    }
}

public record MarkRefundPaid(RefundId refundId) {
    @Apply
    Refund apply(Refund refund) {
        return refund.paid() ? refund : refund.toBuilder().paid(true).build();
    }
}
```

The second time the Model stays as it is and no `MarkRefundPaid` event is published. With an `@AssertLegal` that
throws, the second command is refused and the event handler fails; see `/docs/sdk/manuals/errors`. Use the rule when a
repeat is a mistake of a caller, and the unchanged Model when a repeat is normal.

**The handler calls another party.** Send a key that is the same every time this event is handled, such as the ID of
the refund:

```java
@HandleEvent
void handle(RequestRefund event) {
    Fluxzero.sendWebRequestAndWait(WebRequest.post("https://psp.example/refunds")
            .header("Idempotency-Key", event.refundId().toString())
            .payload(new PspRefund(event.amount())).build());
}
```

## Several handlers for one command

Every handler class that has a method for the command runs. The sender gets the first answer; an error is an answer
too. The other answers are ignored. So let one class answer and make the others passive:

```java
public class Receipts {
    @HandleCommand
    String handle(SendReceipt command) {
        return "sent";
    }
}

public class ReceiptStatistics {
    @HandleCommand(passive = true)
    void handle(SendReceipt command) {
        Fluxzero.publishMetrics(new ReceiptRequested(command.orderId()));
    }
}
```

Within one class only one method runs: the most specific one for the command. This includes passive methods. Do not
put a passive method and a method that answers for the same command in one class; when the passive one runs, the
sender gets no answer.

Test several handler classes with `TestFixture.createAsync()`. With `TestFixture.create()` only the first class that
answers runs, besides the passive ones.

## A passive handler

A passive handler sends no answer. When no other handler answers either, `sendCommandAndWait` ends in a timeout, and
so does `whenCommand` in a test. Send such a command without waiting:

```java
fixture.whenExecuting(fluxzero -> Fluxzero.sendAndForgetCommand(new SendReceipt(orderId, email)))
        .expectMetrics(ReceiptRequested.class);
```

## A result that comes later

Return a `CompletableFuture` when the result comes from work that is still running. The sender gets its value, or
its error.

```java
public record RequestLabel(OrderId orderId) implements Request<String> {
    @HandleCommand
    CompletableFuture<String> handle() {
        return Fluxzero.sendWebRequest(WebRequest.post("https://carrier.example/labels")
                        .payload(new CarrierLabel(orderId)).build())
                .thenApply(response -> response.getPayloadAs(String.class));
    }
}
```

When another thread completes the future, test with `TestFixture.createAsync()`. `TestFixture.create()` does not wait
for it; the test fails with `did not receive a dispatch result in time`. The example above works in both, because the
test answers the web request itself.

## How certain a sent message is

By default a message is stored before the work that sent it counts as done. When a handler sends a message, its
consumer continues only after that message is stored. After a crash before that point the handler runs again, so no
message is lost. The property `fluxzero.publishing.defaultGuarantee` changes this for the whole application.

Pass a `Guarantee` to change this for one message:

```java
Fluxzero.sendCommand(command, Metadata.empty(), Guarantee.SENT);
```

| Guarantee | The message |
| --- | --- |
| `STORED` | Is stored; the default |
| `SENT` | Was sent; it is lost when the Runtime fails before storing it |
| `NONE` | May be lost; for data that can be missed, as metrics are |

`Fluxzero.sendAndForgetCommand(command)` does not wait. With a guarantee it waits until the command is sent or
stored, but not for the result:

```java
Fluxzero.sendAndForgetCommand(command, Metadata.empty(), Guarantee.STORED);
```

A guarantee says nothing about the handler of the message. Only the result tells whether the command succeeded.

## Do not

| Do not | Instead |
| --- | --- |
| Keep a list of handled messages | A command that leaves the Model unchanged, or a key for the other party |
| Let two handler classes answer the same command | One that answers; the others with `passive = true` |
| Pass `Guarantee.STORED` in a handler to be safe | Nothing; it is the default |

## More

Consumers, their threads and their error handling are in `/docs/sdk/manuals/consumers`, sending in
`/docs/sdk/manuals/sending`, and handling again on purpose in `/docs/sdk/guides/replay-while-live`.
