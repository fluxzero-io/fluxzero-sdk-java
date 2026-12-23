# Delayed and periodic work

For work determined by a Model's state, use `@Deadline` on that Model. The returned payload arrives as a command;
its `@AssertLegal` rules protect the current state and its `@Apply` changes it. Returning null cancels stored work.
Cancellation cannot recall an already delivered command. Follow `/docs/sdk/guides/schedule-and-cancel-deadline`
for the complete path and `/docs/sdk/scheduling/model-deadlines` for reevaluation and commit semantics.

Use injected time or `Fluxzero.currentTime()`, and advance fixture time in tests. Do not sleep. Test creation,
cancellation and a delayed command after the state has changed, observing the outcome through a query. Assert the
complete active schedule set when the requirement is about stored work; a dispatch assertion alone is insufficient.

## Work without a Model deadline

Use `@Periodic` on a payload with `@HandleSchedule` for repeating work. The standard example is in
`/docs/sdk/manuals/scheduling`; `/docs/sdk/scheduling/periodic-controls` explains stopping and rescheduling it.

For one-off work that no Model owns, call `Fluxzero.scheduleCommand` with a stable schedule ID and an explicit
deadline. `schedule` instead dispatches to `@HandleSchedule`. Keep the original deadline in the payload when the
handler must compare it with current intent. Absolute deadlines are rounded up to the next whole millisecond;
duration delays are added to `Fluxzero.currentTime()` before rounding.

A repeated schedule ID replaces active work by default. `ifAbsent` checks only the active set: it does not remember
an ID after cancellation, so replay can recreate work. Reconcile current intent instead of blindly rescheduling
an old event. `ScheduleId.of(type, id)` keeps categories distinct for the same domain ID.

If manually scheduled work belongs to a Model's lifetime, use the binding in
`/docs/sdk/scheduling/parent-owned-schedules`. Deletion and erasure cancel that stored work asynchronously;
current-state guards are still required after delivery. Do not schedule from `@Apply` or assume that a returned
in-handler Model value acknowledges its commit. Use declarative deadlines or a tracked post-commit reaction.

## Stored work versus fixture seeding

`givenScheduledCommands` and `givenSchedules` provide a fixture's starting state. They prove behavior from that
state, not that an earlier process persisted it. A restart claim requires retained runtime storage and a fresh
application without manually reseeding schedules. See `/docs/sdk/testing/reconstruction`.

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
