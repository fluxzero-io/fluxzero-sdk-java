# Remember a computed value for a while

`io.fluxzero.sdk.Fluxzero#memoizeIfAbsent`

## Purpose

Some values are slow or costly to get and may be a little old, such as an exchange rate from another service.
`Fluxzero.memoizeIfAbsent` keeps such a value in memory for a set time, so it is fetched once and then reused. It
replaces a static map or a cache class of your own.

## Keep a value for ten minutes

```java
public record GetExchangeRate(@NotBlank String currency) implements Request<Decimal> {
    @HandleQuery
    Decimal handle() {
        return Fluxzero.memoizeIfAbsent(currency, c -> ..., Duration.ofMinutes(10));   // fetch the rate for c
    }
}
```

The first query for a currency fetches the rate; the next ones within ten minutes get the same value without
fetching. After ten minutes the next query fetches it again. The time is the time of Fluxzero, so a test moves it
with `whenTimeElapses`.

Keep the memoized call in a query like this one, even when only one handler needs the value. Other handlers ask for
the rate with the query, the rate is fetched and remembered in one place, and a test checks it with `whenQuery`.

| Need | Use |
| --- | --- |
| Compute a value when it is not there or has expired | `Fluxzero.memoizeIfAbsent(key, k -> ..., lifespan)` |
| Share the value with other classes | `Fluxzero.memoizeGloballyIfAbsent(key, k -> ..., lifespan)` |
| Store a value you already have | `Fluxzero.memoize(key, value, lifespan)` |
| Read a value without computing it | `Fluxzero.getMemoized(key)`, or `null` |
| Many keys, such as a value per customer | `Fluxzero.get().cache().computeIfAbsent(new DiscountKey(customerId), k -> ...)` |

## Edge cases

- **Per class.** The key counts within the class that calls the method: the same key in another class is another
  value. The `Globally` variants share one value across classes.
- **Per running application.** Every running instance of the application keeps its own values, and they are gone
  after a restart. Two test fixtures do not share values either.
- **No limit.** Values without a lifespan stay as long as the application runs, and an expired value is only
  removed when its key is used again. Use it for a key with few values, such as a currency. For many keys use
  `Fluxzero.get().cache()`, which has a maximum size and drops values when memory runs low. Give it a key type of
  your own, such as a record, because the cache also holds the Models.

## Do not

| Do not | Use instead |
| --- | --- |
| Write a static map or a cache class | `Fluxzero.memoizeIfAbsent`, or `Fluxzero.get().cache()` for many keys |
| Call `memoizeIfAbsent` for the same value in several handlers | One query that memoizes, such as `GetExchangeRate` |
| Remember business facts, such as stock or an order status | A Model and a query |
| Use the value as the truth that every instance shares | A Model, or ask the source |

## Types

```java
import io.fluxzero.common.Decimal;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
```

## More

The other overloads are in the Javadoc of `io.fluxzero.sdk.Fluxzero`.
