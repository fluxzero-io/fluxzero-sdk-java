# Handle the past again while new messages go on

This guide shows how to let a handler handle old messages again without holding up the new ones. Use it when a
view must be filled again, or a changed handler must see the past again, and the handler may not fall behind on
what happens now.

**The simple way is often enough.** A handler with a new consumer name and `minIndex = 0` handles the whole log
again and then goes on with new messages; see `/docs/sdk/manuals/consumers`. Until it has caught up, new messages
wait. Follow this guide only when that wait is a problem.

## 1. Give the handler a second consumer for the past

```java
@Consumer(name = "customer-index-rebuild", minIndex = 0, maxIndexExclusive = Rebuild.UNTIL, exclusive = false)
public class CustomerIndex {
    @HandleEvent
    void handle(RegisterCustomer event) {
        Fluxzero.index(new CustomerSummary(event.customerId(), event.details().name()));
    }
}

public class Rebuild {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    public static final long UNTIL = 1_800_000_000_000L << 16;
}
```

- `exclusive = false` lets the handler be in two consumers. It stays in the consumer it had, which goes on with
  new messages, and it is in `customer-index-rebuild` as well, which starts at the beginning of the log.
- `maxIndexExclusive` ends the second consumer. Take the moment of the release: everything after it is handled by
  the first consumer. Without it the handler gets every new message twice, for as long as the annotation is
  there.
- An annotation needs a constant, so the index is written as a number: the time in milliseconds, shifted 16
  bits. `IndexUtils.indexFromTimestamp(instant)` gives the same number.

## 2. Make sure the handler may run twice

The messages before the moment of the release are handled twice: once in the past by the first consumer, and
once now by the second. The two consumers also run at the same time, so an old message can be handled after a
newer one.

- A handler that stores a document under its ID is fine when the document only depends on that one message.
- A handler that sends mail, calls another system or sends a command does that again. Do not use this guide for
  it without a check in the handler.
- A handler whose result depends on the order of messages can end with an old value over a newer one. Use the
  simple way for it.

## 3. Clean up

When the second consumer has reached its end, remove the `@Consumer` annotation, or put back the one the class had.

## Test it

Use the asynchronous fixture; the synchronous one gives each message to its handlers directly and reads nothing
again. Give an event, and expect its effect twice, or once when the effect is a document under an ID:

```java
TestFixture.createAsync(new CustomerIndex())
        .atFixedTime(Instant.parse("2027-01-15T07:59:00Z"))
        .givenEvents("/customers/register-ann.json")
        .whenQuery(new FindCustomers("Ann"))
        .expectResult(result -> result.size() == 1);
```

## See also

- `/docs/sdk/manuals/consumers`: a new name and `minIndex = 0`, the simple way.
- `/docs/sdk/guides/move-handler-between-consumers`: move a handler at a fixed index.
- `/docs/sdk/guides/migrate-document-collection`: store documents again in a new shape.
