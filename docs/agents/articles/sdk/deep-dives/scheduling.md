# Deadlines and scheduling in depth

`io.fluxzero.sdk.scheduling.Deadline`, `io.fluxzero.sdk.scheduling.Periodic`, `io.fluxzero.sdk.modeling.Parent`

## Purpose

This article has the less common forms of delayed and repeating work. Start with `/docs/sdk/manuals/scheduling`.

| Need | Use |
| --- | --- |
| A deadline at a fixed moment, such as the next Monday at 9 | `@Deadline(cron = "0 9 * * MON")` |
| A deadline that depends on the parent or the children | A parent or `Graph<T>` parameter |
| A schedule by hand that ends with a Model | `@Parent` on the ID in the payload |
| Repeating work that waits longer after an error, or stops | `delayAfterError`, `continueOnError`, `CancelPeriodic` |
| Run again, or at another moment, from the handler | The value that a `@HandleSchedule` method returns |
| Repeating work that differs per environment | A property in `cron` |

## More about deadlines

**A cron expression.** The deadline is the first moment that matches after the change. It fires once. The time zone
is UTC unless `timeZone` names another.

```java
@Deadline(cron = "0 9 * * MON", timeZone = "Europe/Amsterdam")
SendWeeklyOffer offer() {
    return subscribed ? new SendWeeklyOffer(customerId) : null;
}
```

**The parent in the decision.** The deadline is decided again when the parent changes. Shortening the hold time in
the policy moves the deadline of every open hold below it:

```java
@Model
public record BookingHold(@EntityId HoldId holdId, @Parent PolicyId policyId, Instant createdAt, boolean confirmed) {
    @Deadline
    Schedule expire(BookingPolicy policy) {
        return confirmed ? null : new Schedule(new ExpireHold(holdId), createdAt.plus(policy.holdDuration()));
    }
}
```

A `Graph<T>` parameter also gives the children. The deadline is then decided again at every change in that graph. Use
these parameters only when the decision needs them; one change of a parent with many children is more work.

| Option | What it does |
| --- | --- |
| `command = false` | Delivers the payload to a `@HandleSchedule` method instead of sending it as a command |
| `cancelOnDeletion = false` | Keeps the deadline when the Model is deleted |

`Fluxzero.loadGraph(orderId).deadlines()` gives the planned time of each deadline by name.

**When a deadline is set again.** A changed time or payload moves a deadline as long as its time has not come. After
that nothing sets it again, until the method returns `null` first and a payload later. A changed cron property, or a
new `@Deadline` on an existing Model, has effect only when a Model changes.

## A schedule by hand that ends with a Model

`@Parent` on the ID in the payload cancels the schedule when that Model is deleted. The Model must exist when the
work is scheduled.

```java
public record SendSurvey(@Parent OrderId orderId) {
    @HandleCommand
    void handle(Order order) {
        Fluxzero.sendAndForgetCommand(new SendEmail(order.details().email(), "How did we do?"));
    }
}
```

A change of the Model does not cancel it. When the work depends on the state of the Model, use `@Deadline`.

## What a schedule handler returns

The value that a `@HandleSchedule` method returns decides what happens next:

| The method returns | A single schedule | A `@Periodic` schedule |
| --- | --- | --- |
| Nothing or `null` | Is done | Runs again at its usual time |
| A `Duration` | Runs again that long after the planned time | The same, then in its usual rhythm |
| An `Instant` | Runs again at that moment | The same, then in its usual rhythm |
| A payload of the same type | Runs again with that payload, after the same delay as before | The next runs have that payload |
| A `Schedule` | That schedule is set | That schedule is set; the repetition ends |
| Another value | Is done | Runs again at its usual time |

A payload of the same type carries what the next run needs to know, such as the number of attempts:

```java
public record CheckExport(ExportId exportId, int attempt) {
}

public class Exports {
    @HandleSchedule
    CheckExport on(CheckExport schedule) {
        boolean ready = Fluxzero.queryAndWait(new IsExportReady(schedule.exportId()));
        if (ready || schedule.attempt() == 5) {
            return null;
        }
        return new CheckExport(schedule.exportId(), schedule.attempt() + 1);
    }
}
```

`Fluxzero.schedule(new CheckExport(exportId, 1), Duration.ofMinutes(10))` starts it; it then runs every 10 minutes, at
most five times. In a stateful handler these values do not change the stored instance.

## More about repeating work

| Need | Use |
| --- | --- |
| Run at once when the application starts | `initialDelay = 0`; by default the first run is after the delay |
| Try again sooner after an error | `delayAfterError = 1`, in the same time unit as `delay` |
| Stop after an error | `continueOnError = false`; by default it continues |
| Stop from the handler | `throw new CancelPeriodic()`; returning `null` does not stop it |
| Start it by hand | `autoStart = false` and `Fluxzero.schedulePeriodic(new RefreshRates())` |
| Switch it off in an environment | A property that is absent there: `@Periodic(cron = "${rates.cron:-}")` |

```java
@Periodic(delay = 10, delayAfterError = 1, timeUnit = TimeUnit.MINUTES)
public record RefreshRates() {
}
```

A handler that fails twice at the start runs after 10, 11, 12 and 22 minutes.

## In a test

`whenTimeElapses` also runs every periodic schedule that became due. To keep one out of a test, take its cron from a
property and switch it off there:

```java
@Periodic(cron = "${poll.cron:0 * * * *}")
```

```java
fixture.withProperty("poll.cron", "-")
```

`TestFixture.create()` runs each schedule at its own time. With `TestFixture.createAsync()` the clock is already at
the end when a handler runs. Test exact times with `TestFixture.create()`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `@Deadline(cron = ...)` for work that repeats | `@Periodic`; a deadline fires once |
| Return `null` to stop a `@Periodic` schedule | `throw new CancelPeriodic()` |
| Take a `Graph<T>` in a deadline for a value of the parent | A parameter of the parent type |

## More

The Javadoc of `Deadline`, `Periodic` and `Schedule` has the exact contract. A schedule in a process is in
`/docs/sdk/deep-dives/stateful`, a payload that handles its own schedule in `/docs/sdk/manuals/local-handling`.
