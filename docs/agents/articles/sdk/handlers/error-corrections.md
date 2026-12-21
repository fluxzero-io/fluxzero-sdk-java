# React to a reported handler failure

Use `@HandleError` when a failure needs an application reaction, such as recording that receipt delivery failed.
Let the original handler throw. Fluxzero reports its error; a separate handler can inspect the error and the
message that caused it. Ordinary transient retries belong to the original consumer's built-in error policy.

## Match the failed operation

```java
@Component
@Consumer(name = "receipt-delivery-failures")
public class ReceiptFailures {
    @HandleError
    @Trigger(value = OrderPaid.class, messageType = MessageType.EVENT,
             consumer = "receipt-delivery")
    void failed(Throwable error, @Trigger OrderPaid event) {
        Fluxzero.sendCommandAndWait(new MarkReceiptUndelivered(event.orderId()));
    }
}
```

`OrderPaid` is the event handled by `receipt-delivery`; `MarkReceiptUndelivered` is a domain command that records
the failure idempotently. It does not send the receipt again. Its rule and transition own the business meaning
of that state. Register both the original delivery handler and this reaction in production and in the fixture.

Keep `Throwable` even when the code does not inspect it. The error log can also contain application log entries
with the same trigger; a trigger-only method can react twice to one failure. The parameter-level `@Trigger`
injects the original payload. The method-level annotation restricts its type, message type and failing consumer.
A correction's own failure must not match the same reaction.

An error reaction does not turn the original request into a success or roll back earlier effects. It is a later
operation and can itself be delivered again. Use a stable business identity and an idempotent transition. For an
external call, use a named local command through the web gateway, as in `/docs/sdk/manuals/web-requests`.

## Error type versus trigger type

`@HandleError.allowedClasses` filters the error payload, while `@Trigger` filters the originating message.
Functional exceptions retain their type. Other uncaught failures are published as `TechnicalException`, so
`IllegalStateException` is not a suitable error-log filter even when that is what the original handler threw.
Use `Throwable` for the general technical-failure reaction above.

The fixture can expose the original exception through `expectError(...)`; that observation does not change the
payload type in the error log. See `/docs/sdk/manuals/errors` for the sender's error boundary.

## Test the reaction through the failing handler

Use `TestFixture.createAsync` with an external HTTP stub that fails deterministically. Drive the real command or
event with a JSON resource. Assert the original error, the `MarkReceiptUndelivered` command, and the final state
through a query. Keep a successful delivery test beside it. Repeating the same error must leave one business
outcome; a failure from a different consumer must not change that outcome.

Do not invoke the error method directly as the integration proof: that skips error publication and trigger
lookup. Do not inject a mock gateway just to bypass the real local integration command.

## Repair after the cause is fixed

Use `/docs/sdk/guides/repair-failed-messages` for a temporary consumer with fixed historical bounds. Use
`/docs/sdk/tracking/error-policy` for built-in retries during ordinary processing. An unbounded error consumer
that immediately resends its trigger can consume its own new failures indefinitely.
