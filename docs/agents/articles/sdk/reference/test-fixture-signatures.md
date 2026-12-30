Use this focused signature map when Java inference turns a fixture result into `Object`, a schedule constructor is
unclear, or a helper returns the wrong phase type. These are the application-facing signatures; keep conceptual test
design in the linked testing articles.

## Choose the result path before calling domain accessors

| Fixture action | Declared result | Type it before domain access |
| --- | --- | --- |
| `whenCommand(...)`, `whenQuery(...)` | `Then<Object>` | `.<ResultType>expectResult(...)` or `expectResult(ResultType.class)` |
| `whenSearching(...)` | `Then<List<R>>` | bind `R` on `fixture.<DocumentType>whenSearching(...)` |
| `whenGet(...)`, `whenPost(...)`, `whenWebRequest(...)` | transport result through `Then<Object>` | `expectWebResult(response -> response.getPayloadAs(BodyType.class)...)` |

Choose this at the first assertion. If one untyped lambda calls `status()`, `total()`, `items()`, and an identifier
accessor, the compiler can report every method as missing from `java.lang.Object`; those diagnostics share one type
inference cause. One supported type witness or class-narrowing step fixes the root rather than each accessor.

## Fixture factories and phase types

```java
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;

TestFixture TestFixture.create(Object... handlers)
TestFixture TestFixture.create(FluxzeroBuilder builder, Object... handlers)
TestFixture TestFixture.createAsync(Object... handlers)
TestFixture TestFixture.createAsync(FluxzeroBuilder builder, Object... handlers)
TestFixture TestFixture.createAsync(
        FluxzeroBuilder builder, Client client, Object... handlers)

Then<Object> TestFixture.whenQuery(Object query)
Then<Object> TestFixture.whenQueryByUser(Object user, Object query)
Then<Object> TestFixture.whenCommand(Object command)
Then<Object> TestFixture.whenPost(String path, Object payload)
Then<Object> TestFixture.whenGet(String path)
Then<Object> TestFixture.whenWebRequest(WebRequest request)
<R> Then<List<R>> TestFixture.whenSearching(
        Object collection, UnaryOperator<Search> constraints)
Given<?> Then.andThen()
```

The overload accepting a `Client` is an integration seam for an externally managed client. Default factories create an
in-memory client. Passing a client does not by itself prove persistence or a process restart; the external store/runtime
must outlive the first application instance and the second instance must reconnect without manual reseeding.

## Diagnose accessor methods missing on `java.lang.Object`

The command, query, and web helpers above return `Then<Object>`. A compiler error such as `cannot find symbol: method
status() on java.lang.Object` means the assertion lambda still sees that declared result type; it is not evidence that
the domain accessor is absent. For command or query results, provide the generic method witness or establish the result
class first:

```java
fixture.whenQuery(new GetItem(itemId))
        .<ItemView>expectResult(view ->
                view.itemId().equals(itemId)
                && view.enabled());

fixture.whenQuery(new GetItem(itemId))
        .expectResult(ItemView.class)
        .expectResult(view -> view.itemId().equals(itemId));

fixture.whenQuery(new ListItems())
        .<List<ItemView>>expectResult(items ->
                items.size() == 2
                && items.getFirst().enabled());
```

For direct search, bind `R` on `whenSearching(...)` instead:

```java
fixture.<ItemView>whenSearching("item-views", search -> search)
        .expectResult(items -> items.stream()
                .allMatch(ItemView::enabled));
```

Web helpers return a transport result through `WebResponse`. Do not call a domain accessor directly in
`expectResult(...)`; decode the payload in `expectWebResult(...)`. The `getPayloadAs(Class<R>)` overload infers
its return type from the class argument, including when chaining a domain accessor:

```java
fixture.whenGet("/api/items/item-1")
        .expectWebResult(response -> response.getStatus() == 200
                && response.getPayloadAs(ItemView.class).enabled());
```

The same overload is available on `WebRequest`, `HasMessage` and `DeserializingObject`. The existing
`<R> R getPayloadAs(Type)` overload remains available for parameterized types and delegates through the same
conversion behavior. A `Type` argument still needs a target type or explicit method witness.

When upgrading source that assigns a `Class<?>` conversion to a specific type, retain the legacy inference explicitly:
`String value = response.getPayloadAs((Type) unknownClass)`. A raw `Class` likewise no longer supplies a concrete return
type without a cast or explicit witness. Recheck `var` locals and overloaded consumers: a concrete class now gives a
more specific static result type. Custom Class overloads can clash on erasure; unrelated interfaces defining the same
default Class method require an explicit override to resolve the conflict, including for previously compiled classes.

If that diagnostic persists, check the static type at the first fixture call and the assertion method being selected
before inspecting the whole fixture bytecode surface.

Relevant `Then<R>` result signatures are:

```java
Then<R> expectResult(Object expected)
<R2 extends R> Then<R2> expectResult(Class<? extends R2> type)
<R2 extends R> Then<R2> expectResult(ThrowingPredicate<R2> predicate)
Then<R> expectNoResult()
Then<R> expectExceptionalResult(Class<? extends Throwable> type)
```

`expectNoResult()` means a successful `null` result. It is not an empty list or an exception. The query's
`Request<R>` generic is always the unwrapped public value type; read query result contracts when a handler returns
`Optional<R>` or the compiler reports that the request handler should return `Optional<...>`.

## Exclude a specific event without excluding all events

```java
Then<R> expectNoEventsLike(Object... events)
<T> Then<R> expectNoEventLike(ThrowingPredicate<T> predicate)
<T> Then<R> expectResultContaining(T... results)
```

`ThrowingPredicate` is `io.fluxzero.common.ThrowingPredicate`. The targeted negative assertions allow unrelated
events; `expectNoEvents()` instead asserts an exactly empty event collection for this When phase. Pass a payload,
payload class, or matcher to `expectNoEventsLike(...)`; use the predicate overload when the forbidden combination
depends on fields:

```java
fixture.whenCommand(command)
        .expectNoEventsLike(PublicationReleased.class);

fixture.whenCommand(command)
        .<PublicationReleased>expectNoEventLike(event -> event.editionId().equals(editionId));

fixture.whenQuery(listQuery)
        .expectResultContaining(expectedView);
```

The last assertion is inclusive: additional collection items may exist. For map results, expected maps/entries
match entries, while other expected items match values. It is not a size, order or exact-result assertion.
Keep exact assertions for duplicate prevention and use targeted exclusion only when other outputs are genuinely
allowed. Read the Kotlin fixture companion for explicit generic arguments and decoded web results.

## Schedule constructors and setup methods

```java
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.scheduling.Schedule;

new Schedule(payload, deadline)
new Schedule(payload, scheduleId, deadline)
new Schedule(payload, metadata, scheduleId, deadline)

fixture.givenSchedules(Schedule... schedules)
fixture.givenScheduledCommands(Schedule... schedules)
```

Use `givenSchedules(...)` for payloads handled by `@HandleSchedule`. Use `givenScheduledCommands(...)` when the persisted
schedule dispatches its payload as a command. `Schedule#getScheduleId()` and `Schedule#getDeadline()` expose the exact
identity and deadline for predicate assertions.

| Setup call | It proves | It does not prove |
| --- | --- | --- |
| `givenSchedules(...)` / `givenScheduledCommands(...)` | Behavior from the scheduler artifacts supplied by this test | That instance A stored them or instance B recovered them |
| `givenModelEvents(Id<?>, Object...)` / `givenModelEvents(String, Class<?>, Object...)` | Current Model replay/application from supplied events, including old serialized JSON after caster registration | Untouched old commits/documents/indexes, cross-SDK storage or process restart |

If a Given call supplies the exact schedule later asserted, describe the test as synthetic reconstruction from supplied
state. Persistence-backed restart requires a retained external client/runtime and a fresh application without manual
reseeding of the events, documents, or schedules being proved.

```java
expectOnlyNewSchedules(Object... expected)
expectOnlySchedules(Object... expected)
expectOnlyScheduledCommands(Object... expected)
expectOnlyActiveScheduledCommands(Object... expected)
```

`expectOnlyNewSchedules` checks When-phase dispatch attempts. `expectOnlySchedules` checks all active schedules, but scheduled
commands are still wrapped in `ScheduledCommand`. `expectOnlyScheduledCommands` unwraps commands from **When-phase
dispatch attempts only**. `expectOnlyActiveScheduledCommands` unwraps commands from **all active schedules**, including Given and
earlier phases. It excludes ordinary `@HandleSchedule` payloads; `expectNoSchedules()` checks absence of both kinds.
Complete-active assertions use the local fixture store. The new command assertion fails explicitly with a non-local
scheduling client rather than treating observed remote writes as a complete inventory.

```java
Predicate<Schedule> expected = s -> s.getScheduleId().equals("reminder-1")
        && s.getDeadline().equals(deadline)
        && s.getPayload().equals(new RunReminder(reminderId, deadline));

fixture.whenCommand(new RescheduleReminder(reminderId, deadline))
        .expectOnlyActiveScheduledCommands(expected);
```

Use `java.util.function.Predicate<Schedule>` as the varargs argument. The payload is already the command; no manual
deserialization is needed. A plain `Schedule` expectation checks payload, expected metadata and deadline, **not ID**;
use the predicate to include ID. No arguments assert zero active scheduled commands. A green
`expectOnlyScheduledCommands(newCommand)` alone does not prove that a previously scheduled command was cancelled.
