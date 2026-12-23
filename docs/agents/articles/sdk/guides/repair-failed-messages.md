# Repair a bounded set of failed messages

Use this after fixing the cause of failures in a known consumer. The example retries receipt delivery for tickets
issued during an incident. The original delivery consumer calls a local `SendReceipt` command; that command calls
the external service through the web gateway. See `/docs/sdk/manuals/web-requests` for that integration.

## 1. Fix the cause and select the errors

Find the failing consumer and original payload in the error log. Choose an inclusive start and exclusive end of
the **error log**, both before the repair starts. These bounds describe when errors were recorded, not when the
original tickets were issued. Check that the selected errors and their triggers are still retained.

The external service must deduplicate receipt delivery with a stable business key, such as `ticketId`. A timeout
can mean that a receipt was delivered but its acknowledgement was lost. Repeating the operation must be safe.

## 2. Add a temporary repair consumer

```java
@Component
@Consumer(name = "receipt-repair-20261219", minIndex = ReceiptRepair.FROM,
          maxIndexExclusive = ReceiptRepair.UNTIL)
public class ReceiptRepair {
    // Errors recorded on 2026-12-19 UTC. Replace both bounds for the actual incident.
    public static final long FROM = 1_797_638_400_000L << 16;
    public static final long UNTIL = 1_797_724_800_000L << 16;

    @HandleError
    @Trigger(value = IssueTicket.class, messageType = MessageType.EVENT,
             consumer = "receipt-delivery")
    void repair(Throwable error, @Trigger IssueTicket event) {
        Fluxzero.sendCommandAndWait(new SendReceipt(event.ticketId(), event.email()));
    }
}
```

Use a new, incident-specific consumer name so an old stored position cannot skip this range. `@Component` makes
this ordinary handler discoverable in Spring. The numeric bounds are milliseconds since 1970 shifted 16 bits;
`IndexUtils.indexFromTimestamp(instant)` computes them. Annotation values must be constants.

The `Throwable` parameter excludes ordinary log entries that carry the same trigger. The method-level `@Trigger`
selects the event and the consumer that failed. Retrying only `SendReceipt` avoids repeating unrelated reactions
to the original event. `sendCommandAndWait` makes a new failure visible before the repair invocation completes.

Keep the default error policy for this one-off attempt: report a failed repair and continue. Its new error lies
outside the historical range. Do not extend the end to include the running repair, add `exclusive = false`, or
resend the original event to every consumer.

## 3. Verify and remove

Record the selected range and expected business keys before starting. Check delivery at the external boundary,
including already-delivered keys, and inspect new errors from the repair consumer. Reaching the end of the range
means scanning finished; it does not mean every receipt succeeded. Resolve any remaining failures in a separately
bounded run after fixing their cause. Then remove the temporary handler.

In an asynchronous fixture, test successful delivery, one transient failure with the original consumer's built-in
retry policy, a matching error that triggers repair, and a repair that fails without looping. Also test a different
trigger and consumer. A fixture started before the incident can test routing but does not prove a later deployment
reads old errors: qualify historical start/end positions with retained logs and a fresh repair consumer.

## See also

- `/docs/sdk/manuals/errors`: functional errors and reactions to failure.
- `/docs/sdk/handlers/error-corrections`: trigger matching and correction semantics.
- `/docs/sdk/tracking/error-policy`: built-in recovery during normal consumption.
