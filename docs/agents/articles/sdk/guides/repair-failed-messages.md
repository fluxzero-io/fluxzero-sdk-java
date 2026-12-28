# Repair failed messages

This guide shows how to do the work again of messages that failed during an incident. The example is a consumer
`receipt-delivery` that sends a receipt for every issued ticket, and that failed for a day.

If a handler must try again by itself after a short failure, set an error handler on its consumer instead; see
`/docs/sdk/manuals/consumers`.

## 1. Fix the cause

Fix the cause and deploy that first. Make sure that the work may be done twice: a receipt can have been sent although
the answer was lost. Give the other system a fixed key, such as the ticket ID.

## 2. Choose the period

Find the errors in the error log. Take a start and an end around the moments at which the errors were **recorded**. Both
must lie before the repair starts.

## 3. Add a repair consumer

```java
@Component
@Consumer(name = "receipt-repair-20261219", minIndex = ReceiptRepair.FROM, maxIndexExclusive = ReceiptRepair.UNTIL)
public class ReceiptRepair {
    /** 2026-12-19 and 2026-12-20, 00:00 UTC, in milliseconds since 1970, as an index. */
    static final long FROM = 1_797_638_400_000L << 16;
    static final long UNTIL = 1_797_724_800_000L << 16;

    @HandleError
    @Trigger(messageType = MessageType.EVENT, consumer = "receipt-delivery")
    void repair(Throwable error, @Trigger IssueTicket event) {
        Fluxzero.sendCommandAndWait(new SendReceipt(event.ticketId(), event.email()));
    }
}
```

1. Give the consumer a new name for every repair.
2. Name the message type and the consumer that failed in `@Trigger`.
3. Do only the work that failed. Do not publish the event again: every other handler would get it too.

Why each of these is needed is in `/docs/sdk/manuals/errors`.

## 4. Deploy and check

Note which tickets must get a receipt before you deploy. Check afterwards that each of them has one, and look for new
errors of `receipt-repair-20261219`. If some failed again, fix the cause and repeat from step 2 with a new name and a
new period.

## 5. Clean up

Remove `ReceiptRepair`.

## See also

- `/docs/sdk/manuals/errors`: handling failures.
- `/docs/sdk/handlers/error-corrections`: `@Trigger` and corrections.
