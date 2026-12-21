# Schedule and cancel a deadline

Use `@Deadline` on the Model that the deadline belongs to. The method states what should happen and when, given the
Model's current state. Fluxzero schedules, moves and cancels the work whenever a Model change alters that answer.
There is no schedule call and no cancel call in your code.

## Declare the deadline

A booking hold expires unless it is confirmed first.

```java
@Model
public record BookingHold(@EntityId HoldId holdId, Instant expiresAt, boolean confirmed) {
    @Deadline
    Schedule expiry() {
        return confirmed ? null : new Schedule(new ExpireBookingHold(holdId), expiresAt);
    }
}
```

The payload is sent as a command at `expiresAt`. Handle it like any other command:

```java
public record ExpireBookingHold(HoldId holdId) {
    @AssertLegal
    void assertUnconfirmed(BookingHold hold) {
        if (hold.confirmed()) {
            throw BookingErrors.alreadyConfirmed;
        }
    }

    @Apply
    BookingHold apply(BookingHold hold) {
        return null;
    }
}
```

`BookingErrors.alreadyConfirmed` is the domain's `IllegalCommandException` constant. Cancellation stops pending
work; this rule also protects a confirmed hold from an expiry command that has already been delivered.

## What changes the schedule

| Model change | Effect |
| --- | --- |
| The hold is created | The deadline is scheduled |
| `expiresAt` changes while it is still in the future | The deadline moves |
| `confirmed` becomes `true`, so the method returns `null` | The deadline is cancelled |
| The hold is deleted | The deadline is cancelled |
| Any other field changes | Nothing |

## A fixed delay instead of a stored time

Return the payload and put the timing on the annotation. The delay counts from the change that first produced the
payload.

```java
@Deadline(value = "warning", delay = 1, timeUnit = TimeUnit.HOURS)
WarnBookingHold warning() {
    return confirmed ? null : new WarnBookingHold(holdId);
}
```

Give each deadline on a Model its own name, such as `"warning"` here. `cron` works the same way and fires once, at
the first match.

## Test it

```java
TestFixture.create()
        .atFixedTime(start)
        .givenCommands("/booking/place-hold.json")
        .whenCommand("/booking/confirm-hold.json")
        .expectOnlyActiveScheduledCommands();
```

The place-hold fixture gives `expiresAt` fifteen minutes after `start`. Also send `"/booking/expire-hold.json"`
after confirmation and expect `BookingErrors.alreadyConfirmed` and no events.

Assert the complete set of active scheduled commands after creation, after a change and after cancellation. Use
`whenTimeElapses(...)` to prove that the command arrives.

## Keep in mind

- The method must be pure: derive the time from Model state, not from the clock.
- The handler of the deadline command must still check the Model's state. A deadline that has already been delivered
  cannot be recalled.
- A deadline whose time has passed is not rescheduled by a later change. Return `null` first and a payload later to
  start a new one.

## When no Model owns the work

Use `Fluxzero.scheduleCommand(command, scheduleId, deadline)` and `Fluxzero.cancelSchedule(scheduleId)`, with a
stable schedule ID. For recurring work, put `@Periodic` on the payload. See `/docs/sdk/scheduling`.

All options and guarantees of `@Deadline`: `/docs/sdk/scheduling/model-deadlines`.
