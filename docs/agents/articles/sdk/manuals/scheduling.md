# Deadlines and scheduling

`io.fluxzero.sdk.scheduling.Deadline`

## Purpose

Scheduling is for work that happens later. There are two main uses, each with its own way:

| The work | Use |
| --- | --- |
| Follows from the state of a Model: an order that expires when it is not paid, a reminder before a trial ends | `@Deadline` on the Model |
| Repeats on a rhythm of its own: polling another party, a nightly clean-up | `@Periodic` on a payload |

Nearly all delayed work in a domain is of the first kind. Scheduling by hand is the exception:

| The work | Use |
| --- | --- |
| Belongs to a process in a stateful handler | `Fluxzero.schedule` in that handler; see `/docs/sdk/manuals/stateful` |
| Something else that no Model owns | `Fluxzero.scheduleCommand` |

## A deadline on a Model

```java
@Model(searchable = true)
@With
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details, OrderStatus status) {
    @Deadline(delay = 30, timeUnit = TimeUnit.MINUTES)
    ExpireOrder expire() {
        return status == OrderStatus.AWAITING_PAYMENT ? new ExpireOrder(orderId) : null;
    }
}

public record ExpireOrder(@NotNull OrderId orderId) {
    @AssertLegal
    void assertAwaitingPayment(Order order) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            throw OrderErrors.notAwaitingPayment;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.CANCELLED);
    }
}
```

The method says what should happen later, given the Model as it is now. Fluxzero calls it after every change of
the Model and does the rest:

| The method returns | What happens |
| --- | --- |
| A payload, where there was none | The deadline is set: the payload is sent as a command after the delay |
| The same payload as before | Nothing; the deadline keeps its original time |
| `null` | The deadline is cancelled |

So nothing is scheduled or cancelled by hand. Placing the order sets the deadline; paying it makes the method
return `null`, which cancels it. When the time comes, `ExpireOrder` arrives as an ordinary command, with its own
`@Apply` and rules. It is sent as the system user.

Cancelling a deadline cannot recall a command that is already delivered. The command keeps its `@AssertLegal`
rule, so a paid order cannot be cancelled by a delayed expiry.

The method only reads the Model. It does not send, load or look at the clock.

## Options of a deadline

| Need | Use |
| --- | --- |
| A moment that depends on the Model, such as a date in it | Return a `Schedule` with that time instead of a payload |
| The next moment of a cron expression | `@Deadline(cron = "0 9 * * MON")` |
| More than one deadline on a Model | A method and a name for each: `@Deadline("expire")`, `@Deadline("remind")`. The name tells them apart when the Model changes; two without a name stop the application at start |
| A parent or the children in the decision | A parameter of the parent Model type or a `Graph<T>`. The deadline is then decided again at every change in that graph, so use it only when the decision needs them |
| A timing that differs per environment | A property in the annotation: `@Deadline(cron = "${order.expiry.cron}")` |

## Work that repeats

```java
@Periodic(delay = 1, timeUnit = TimeUnit.HOURS)
public record RefreshRates() {
}

public class Rates {
    @HandleSchedule
    void handle(RefreshRates schedule) {
        Fluxzero.sendAndForgetCommand(new StoreRates());
    }
}
```

Repeating work has no Model behind it: the application polls another party for new data, or cleans up at night.
The schedule starts by itself when the application has a handler for it, and repeats after every run. Use
`@Periodic(cron = "0 3 * * *")` for fixed moments.

## Delayed work that no Model owns

```java
public class Surveys {
    @HandleEvent
    void handle(MarkOrderPaid event) {
        Fluxzero.scheduleCommand(new SendSurvey(event.orderId()), "survey-" + event.orderId(), Duration.ofDays(7));
    }

    @HandleEvent
    void handle(CancelOrder event) {
        Fluxzero.cancelSchedule("survey-" + event.orderId());
    }
}
```

`scheduleCommand` sends the payload as a command at that time. `Fluxzero.schedule` delivers it to a
`@HandleSchedule` method instead. The schedule ID makes it possible to cancel or replace the schedule; scheduling
again with the same ID replaces it.

## In a test

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenTimeElapses(Duration.ofMinutes(30))
        .expectEvents("/ordering/expire-order.json");
```

The event shows that the order did expire. `expectCommands` also passes when a rule refuses the command.

`whenTimeElapses` and `givenElapsedTime` move the clock and run what became due. `expectScheduledCommands(payload)`
checks that a command was scheduled by the `when`. Test both sides of a deadline: that it comes, and that it does
not come after the change that cancels it.

## Edge cases

- **A deadline whose time has passed.** Once the time has arrived, a changed payload or timing does not set the
  deadline again. Return `null` first and a payload later to start a new one.
- **A Model that is deleted.** Its deadlines are cancelled.
- **A schedule for a Model that no longer exists.** A handler that takes the Model is not called; see
  `/docs/sdk/manuals/parameters`.
- **Periodic schedules in a test.** `whenTimeElapses` also runs every periodic schedule that became due. To keep
  one out of a test, take its cron from a property and switch it off there:
  `@Periodic(cron = "${poll.cron:0 * * * *}")` and `fixture.withProperty("poll.cron", "-")`.

## Do not

| Do not | Use instead |
| --- | --- |
| Call `Fluxzero.scheduleCommand` or `cancelSchedule` for work that follows from a Model | `@Deadline` on the Model |
| Schedule in `@Apply` | `@Deadline`; `@Apply` only returns the new state |
| Cancel a deadline by hand when the state changes | Let the deadline method return `null` for that state |
| Handle the payload of a deadline with `@HandleSchedule` | `@Apply` in the payload; it arrives as a command |
| Leave the deadline's command without a rule for the state it needs | `@AssertLegal` in the command, such as "not paid yet". A deadline is cancelled when the Model changes, but one that was already sent still arrives |
| Use a thread, a timer or `sleep` | One of the ways above |
| Read the clock in a deadline method | `delay`, `cron` or a `Schedule` with a time from the Model |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
```

## More

The Javadoc of `Deadline` gives the exact rules for when a deadline is set again. A worked example is in
`/docs/sdk/guides/schedule-and-cancel-deadline`, the controls of periodic schedules in
`/docs/sdk/scheduling/periodic-controls`, and the rest in `/docs/sdk/scheduling`.
