# Move a handler to another consumer

This guide shows how to give a handler its own consumer in a running application, without missing a message or handling
one twice. The example is `CustomerIndex`, which shares the default consumer of its package with `OrderIndex`.

If it is no problem to miss the few messages that wait at the moment of the release, only add
`@Consumer(name = "customer-index")`; see `/docs/sdk/manuals/consumers`.

If the handler must go back to a shared consumer, or the consumers are configured on the builder, follow the same steps
with the code in `/docs/sdk/deep-dives/replaying-and-moving-handlers`.

## 1. Choose the moment

Take a moment after the release is fully rolled out. Every instance with the old code must be gone by then.

## 2. Add the consumer

```java
@Consumer(name = "customer-index", minIndex = CustomerIndex.CUTOVER, exclusiveBeforeMinIndex = false)
public class CustomerIndex {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    static final long CUTOVER = 1_800_000_000_000L << 16;

    @HandleEvent
    void handle(RegisterCustomer event) {
        ...
    }
}
```

1. Use a consumer name that was not used before.
2. Set `CUTOVER` to the chosen moment.
3. Keep `exclusiveBeforeMinIndex = false`: the old consumer then handles everything before that moment.

## 3. Test the move

Use the asynchronous fixture. Give one event before the moment and one after it; each must have its effect once:

```java
TestFixture.createAsync(new OrderIndex(), new CustomerIndex())
        .atFixedTime(Instant.parse("2027-01-15T07:59:00Z"))
        .givenEvents("/customers/register-ann.json")
        .givenElapsedTime(Duration.ofMinutes(2))
        .givenEvents("/customers/register-bob.json")
        .whenQuery(new FindCustomers())
        .expectResult(result -> result.size() == 2);
```

## 4. Deploy

Deploy as usual. If old code may still run at the chosen moment, choose a later moment and deploy again before it.

## 5. Clean up

When the old consumer has handled everything before the moment, remove `minIndex`, `exclusiveBeforeMinIndex` and the
constant. Keep `@Consumer(name = "customer-index")`.

## See also

- `/docs/sdk/manuals/consumers`: consumers.
- `/docs/sdk/deep-dives/replaying-and-moving-handlers`: how the move works, moving back, and consumers on the builder.
