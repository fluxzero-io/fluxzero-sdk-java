# Schedule and cancel a deadline

This guide shows how to let something happen at a later moment, unless a Model changes before that. The example is a
booking hold that expires unless it is confirmed.

If the work does not follow from the state of a Model, choose another way in `/docs/sdk/manuals/scheduling`.

## 1. Declare the deadline on the Model

```java
@Model
public record BookingHold(@EntityId HoldId holdId, Instant expiresAt, boolean confirmed) {
    @Deadline
    Schedule expiry() {
        return confirmed ? null : new Schedule(new ExpireBookingHold(holdId), expiresAt);
    }
}
```

Return `null` for every state in which nothing must happen. Do not schedule or cancel anything yourself: Fluxzero sets,
moves or cancels the deadline when the Model changes.

If the delay is fixed, or the Model needs more than one deadline, see "Deadline options" in
`/docs/sdk/manuals/scheduling`. If the time depends on a parent or a cron expression, see
`/docs/sdk/deep-dives/scheduling`.

## 2. Handle the command

The payload arrives as a command at `expiresAt`:

```java
public record ExpireBookingHold(@NotNull HoldId holdId) {
    @AssertLegal
    void assertNotConfirmed(BookingHold hold) {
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

Always add the rule, although a confirmation cancels the deadline. The command can still come for a confirmed hold:

- The confirmation came just too late: the command was sent a moment before.
- Someone else sent the command, such as an administrator or another handler, without a schedule.

## 3. Test the deadline

```java
final TestFixture fixture = TestFixture.create()
        .atFixedTime(Instant.parse("2027-01-15T08:00:00Z"))
        .givenCommands("/booking/place-hold.json"); // expires at 08:15

@Test
void anOpenHoldExpires() {
    fixture.whenTimeElapses(Duration.ofMinutes(15))
            .expectEvents("/booking/expire-hold.json");
}

@Test
void aConfirmationCancelsTheDeadline() {
    fixture.whenCommand("/booking/confirm-hold.json")
            .expectNoSchedules();
}

@Test
void aConfirmedHoldCannotExpire() {
    fixture.givenCommands("/booking/confirm-hold.json")
            .whenCommand("/booking/expire-hold.json")
            .expectExceptionalResult(BookingErrors.alreadyConfirmed);
}
```

## See also

- `/docs/sdk/manuals/scheduling`: when a deadline is set, moved or cancelled, and the other kinds of delayed work.
- `/docs/sdk/deep-dives/scheduling`: the less common options.
