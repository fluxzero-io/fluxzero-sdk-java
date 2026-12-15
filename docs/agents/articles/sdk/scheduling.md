Use scheduling when a message should run later or periodically. Keep time deterministic with `Fluxzero.currentTime()` or injected time; do not use `Instant.now()` in scheduling logic.

Use `@Parent` on a schedule payload or `Schedule.withParents(...)` when delayed work belongs to a committed Model's
lifetime. Direct `@Apply → null`, cascade deletion and hard erasure asynchronously cancel that work without a cleanup
consumer. This does not recall delivered messages or replace current-intent guards. Read
`/docs/sdk/scheduling/parent-owned-schedules` for lifetime, replacement and testing semantics.

For deadline tests, prove the required boundary rather than only the happy-path delivery: exact active-schedule counts,
cleanup after every relevant terminal path, stale or duplicate delivery, and the distinction between synthetic schedule
seeding and persistence-backed restart belong in the verification-boundaries and reconstruction guidance.

When one of several competing commands is rejected, identify that command and assert that no active schedule carries
its ID or payload; then prove every remaining schedule belongs to the winner. `givenSchedules(...)` and
`givenScheduledCommands(...)` supply expected scheduler state to a fixture. They can prove behavior from that state, but
not that an earlier application persisted it or that a fresh application restored it without reseeding.

Before calling deadline behavior complete, keep these evidence rows independent: exact creation ID and deadline; the
value immediately before and at each boundary; the complete active set after every terminal path; stale and duplicate
delivery against every materially different current state; and synthetic reconstruction versus retained-store restart.
One successful expiry or one terminal cleanup path does not prove the symmetric rows.

Choose the dispatch shape deliberately:

- `Fluxzero.schedule(...)` publishes a schedule message handled by `@HandleSchedule`.
- `Fluxzero.scheduleCommand(...)` dispatches the payload as a command at the deadline.
- `Fluxzero.schedulePeriodic(...)` uses `@Periodic` metadata.
- `Fluxzero.cancelSchedule(...)` cancels by schedule ID.

```java
Fluxzero.schedule(
    new ExpireInvite(inviteId),
    "ExpireInvite-" + inviteId,
    Duration.ofDays(7)
);
```

```java
Fluxzero.scheduleCommand(
    new ArchiveProject(projectId),
    "ArchiveProject-" + projectId,
    Fluxzero.currentTime().plus(Duration.ofDays(30))
);
```

`schedule` and `scheduleCommand` use the first millisecond at or after the requested instant. For a
`Duration`, the SDK adds the delay to `Fluxzero.currentTime()` before rounding. Keep the original deadline
in the payload for state comparisons. Guard against clock skew and stale deliveries. Existing timers and
automatic periodic timing keep their deadlines.

Schedule IDs are part of the contract. If a schedule with the same ID already exists, the default behavior replaces it.
Prefer `ScheduleId.of(type, id)` when different schedule categories use the same domain ID. Pass the same typed value
to schedule, look up and cancel; Fluxzero persists its stable `type:id` string representation. `MessageScheduler`
exposes typed default overloads, so custom scheduler implementations do not need additional methods.
Use the overloads with `ifAbsent = true` when a create-if-missing semantic is required. That flag checks the active set;
it does not remember that an ID existed before cancellation. In a tracked event consumer, replaying an older event can
therefore recreate cancelled work. Reconcile the complete desired active set from current Model state instead of
blindly repeating the historical event's effect.

For Model-derived delayed work, prefer `@Deadline`: return a `Schedule`, or a payload with one-shot cron/delay on the annotation. Concrete scheduler changes and reserved Model metadata participate in the same commit. Graph.deadlines() exposes the recorded time per category; a passed original time suppresses replacement until an explicit null-to-payload cycle. Ancestor/Graph parameters enable targeted reevaluation. Reads and replay do not schedule work. See declarative Model deadlines. For manual scheduling, do not schedule or cancel immediately after `assertAndApply(...).get()` in the same handler: that value is not a commit acknowledgement. Persist intent and use a tracked post-commit consumer instead.

```java
Fluxzero.schedule(
    new SendReminder(taskId),
    "Reminder-" + taskId,
    Fluxzero.currentTime().plus(Duration.ofHours(2))
);
```

A non-periodic `@HandleSchedule` method can return an `Instant` or a `Duration` for the next run. A returned
duration starts at the previous scheduled time. Both forms round the resulting deadline up to a whole
millisecond. Returning `null` or `void` ends the chain. With `@Periodic`, a `null` or `void` result keeps
the periodic schedule active. Read periodic controls before combining return values with recurring scheduling.

```java
@HandleSchedule
Duration poll(PollProvider tick) {
    pollExternalProvider();
    return Duration.ofMinutes(5);
}
```

Use `@Periodic` for recurring schedules:

```java
@Periodic(delay = 5, timeUnit = TimeUnit.MINUTES)
public record PollProvider() {
}
```

```java
@Periodic(cron = "0 0 * * MON", timeZone = "Europe/Amsterdam")
public record WeeklyDigest() {
}
```

Throw `CancelPeriodic` from the handler to stop a periodic schedule from inside its own execution.

Test scheduling with `TestFixture` time movement and schedule assertions. Do not sleep in tests; advance fixture time to
trigger schedules. To prove behavior from a supplied deadline, use synthetic reconstruction in a new fixture with
`givenScheduledCommands(...)` for command deadlines or `givenSchedules(...)` for ordinary schedule payloads. Those
Given calls do not prove that a schedule survived persistence restart; that requires a retained external runtime and a
fresh application without manual reseeding.

## Delivery and completion

In SDK 2.x, schedule and scheduled-command convenience methods use `Guarantee.DEFAULT` and return without waiting
for a remote acknowledgement. The default is `STORED`, independent of `fluxzero.defaults.version`; configure
`fluxzero.publishing.defaultGuarantee` (`FLUXZERO_PUBLISHING_DEFAULT_GUARANTEE`) to override it. Cancellation also
uses `DEFAULT`. Active tracking batches await their outgoing scheduling commands before committing position.
Outside tracking, use the explicit overload returning a future to observe acknowledgement/failure:
`messageScheduler.schedule(schedule, false, Guarantee.STORED)` (Java and Kotlin). Only awaiting that future proves
that the schedule was stored; a scheduled message's handler completes later. Already-completed failures are still
reported synchronously by convenience methods. Parent binding and local timer installation are part of completion.

Framework scheduling retains its own completion requirements: periodic initialization and automatic rescheduling
await `STORED`, and framework cancellation awaits `SENT`. An application delivery-default override does not weaken
these internal boundaries. Custom schedulers retain their existing cancellation contract. The public convenience
methods remain non-blocking in SDK 2.x; SDK 1.x retains its synchronous convenience methods.
