# Replay old messages without delaying new ones

This guide shows how to let a handler handle old messages again while it keeps up with the new ones, for example to
fill a view again after a change.

If new messages may wait until the replay is done, do not follow this guide. Give the handler a new consumer name and
`minIndex = 0`; see `/docs/sdk/manuals/consumers`.

## 1. Check that the handler can run twice

During the replay a message can be handled twice, and an old message can be handled after a newer one. Go on when that
gives the same result, as for a handler that stores one document per customer under the ID of that customer.

If the handler sends mail, calls another system or depends on the order of messages, first read
`/docs/sdk/deep-dives/replaying-and-moving-handlers`.

## 2. Add a replay consumer

```java
@Consumer(name = "customer-index-replay", minIndex = 0, maxIndexExclusive = CustomerIndex.REPLAY_UNTIL,
          exclusive = false)
public class CustomerIndex {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    static final long REPLAY_UNTIL = 1_800_000_000_000L << 16;

    @HandleEvent
    void handle(RegisterCustomer event) {
        Fluxzero.index(new CustomerSummary(event.customerId(), event.details().name()));
    }
}
```

1. Set `REPLAY_UNTIL` to a moment just after the release is fully rolled out.
2. Keep `exclusive = false`. The handler then also stays in the consumer that it has without this annotation: that of a
   `@Consumer` on its package, one that is configured on the builder, or else the default consumer of its package. That
   consumer goes on with the new messages.

If the class already has a `@Consumer`, do not replace it: the handler would leave that consumer. Put the replay
consumer on a subclass; see `/docs/sdk/deep-dives/replaying-and-moving-handlers`.

## 3. Test the replay

Use the asynchronous fixture, with a time before `REPLAY_UNTIL`. Both consumers get the event; the view must be right:

```java
TestFixture.createAsync(new CustomerIndex())
        .atFixedTime(Instant.parse("2027-01-15T07:59:00Z"))
        .givenEvents("/customers/register-ann.json")
        .whenQuery(new FindCustomers("Ann"))
        .expectResult(result -> result.size() == 1);
```

## 4. Deploy, and remove the replay consumer

Deploy the application. When the view is complete, remove the annotation and the constant.

## See also

- `/docs/sdk/manuals/consumers`: consumers, and the replay with a new name.
- `/docs/sdk/deep-dives/replaying-and-moving-handlers`: what to consider before a replay, and a class with its own
  consumer.
