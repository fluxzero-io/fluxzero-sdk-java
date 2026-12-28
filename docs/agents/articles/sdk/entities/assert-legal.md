`@AssertLegal` validates whether a command may be applied. Use it for business invariants and ownership checks that depend on current state or sender context.

```java
@AssertLegal
void assertOwner(Project project, Sender sender) {
    if (!project.ownerId().equals(sender.userId())) {
        throw ProjectErrors.unauthorized;
    }
}
```

Assertions may load or query data when needed, but they must not perform updates. Keep error types grouped in a domain error interface so tests can assert the exact rule that failed.

Assertion methods can inject the current entity, ancestors, the payload, metadata, the full message, and user context. Use nullable parameters when absent entities are legal for a create path.

If an assertion returns a non-null object, Fluxzero inspects that object for further `@AssertLegal` methods. Use this only when it makes nested legality reusable; otherwise return `void`.

For Aggregates, `afterHandler = true` validates the final state before automatic commit, including updates made later in the same handler. A direct `assertAndApply` call outside a handler checks its own final state. Most domains should keep assertions independent enough that ordering does not matter.

Throw domain errors built from Fluxzero `FunctionalException` helpers/constants so callers receive functional failures instead of infrastructure errors.

Security annotations are good coarse gates. Put state-dependent authorization, ownership, quota, and cross-Model legality in `@AssertLegal` so the rule is tested with the domain behavior.

Use Jakarta validation for payload shape, nullability, and scalar constraints. Use `@AssertLegal` for rules that depend on existing state, user context, other Models, or current search/query results.

For Models, injected state and actual Graph navigation participate in the evaluation read set. Use `RETRY` or `FAIL`
for assertion invariants; `ACCEPT` retains apply dependencies only. Empty child scopes count, whereas arbitrary
search/query results are not automatically protected. Read Model and Graph conflicts for the precise boundaries.

Declare the rules and `@Apply` methods of a Model that is a sealed interface on that interface. A direct update runs what
its registered types declare, so it skips a rule on a record of which only the interface is registered.

## Order

A rule with a higher `priority` runs first. With the same priority, rules with `cascade = true` run first, then the
rules in the command, then the other rules on the Model. The parent of a child that a command creates is known only
after `@Apply`, so its `cascade` rules run after the rules in the command. Rules with `afterHandler = true` run last,
in the same order among themselves. Checks that an interceptor retains with `assertCurrent` run before that interceptor,
so before the `cascade` rules.

## Check a command without sending it

`Fluxzero.assertLegal(command)` throws the error that `Fluxzero.assertAndApply(command)` would throw: a violated
constraint, a missing or already existing Model, a refused rule or a parent constraint. Nothing is stored or
published. Rules with `afterHandler = true` do not run. The state can change before the command is sent, so sending it
can still fail. Role annotations on the command are checked only when it is sent.

Interceptors, applies and `@Deadline` methods run in memory during the check, so keep them free of side effects. The
check is stricter than sending in one respect: it also runs the matching `cascade` rules of Models that the command only
reads, and of parents that an apply exempts with `ancestorValidation = DISABLED`.

`graph.assertLegal(command)` checks the command for the Model of that Graph, as `graph.assertAndApply(command)` would
execute it: on the current state, also if the Graph shows an older one. Staged changes count, so
`graph.stageChanges().apply(first).assertLegal(second)` checks `second` after `first`. The matching rules of that Model
and the matching `cascade` rules of its parents always run, also if the command itself has no rule, `@Apply` or ID for it.

Some refusals still come only from the commit: a Model that an apply returns in a list or as a dynamically typed value
without reading it is not looked up, so an existing one gives a conflict later. An alias that already belongs to
another Model, and a parent that is below the Model itself, are also only refused by the commit. A check inside a rule or
interceptor also leaves parent constraints, deadlines and the rules of Models that a deletion would delete along with it
unchecked.

Do not call it inside a Model `@Apply`; use an `@AssertLegal` rule. In an `@Apply` it checks only the live update: while
a Model is rebuilt from its events, `Fluxzero.assertLegal` checks nothing and `Fluxzero.assertAndApply` applies nothing.
Catching the refusal there to choose the new state gives a different state after a rebuild.

`Fluxzero.assertAndApply` inside a live Model `@Apply` joins the active commit. The update runs after that apply returns,
stores its own event, and commits or is refused together with the outer update; inside `Fluxzero.assertLegal` it is only
checked. The apply cannot read its result or catch its refusal. Prefer returning several updates from `@InterceptApply`.
An update that an `@AssertLegal` or `@InterceptApply` method starts this way is a separate commit, which stays when the
outer update is refused.

## A separately addressed Model invariant

An independent Product must remain active when a Reservation is committed. Bind its ID explicitly in the command;
it does not need a parent relation to the Reservation:

```java
@Model record Product(@EntityId String productId, boolean active) {}
@Model record Reservation(@EntityId String reservationId) {}

record Reserve(String reservationId, String productId) {
    @AssertLegal
    void check(@jakarta.annotation.Nullable Product product) {
        if (product == null || !product.active()) {
            throw new IllegalCommandException("Product is not active");
        }
    }

    @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
    Reservation apply() { return new Reservation(reservationId); }
}
```

In Kotlin, the same binding uses a nullable Model parameter:

```kotlin
@Model data class Product(@EntityId val productId: String, val active: Boolean)
@Model data class Reservation(@EntityId val reservationId: String)

data class Reserve(val reservationId: String, val productId: String) {
    @AssertLegal
    fun check(product: Product?) {
        if (product?.active != true) throw IllegalCommandException("Product is not active")
    }

    @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
    fun apply() = Reservation(reservationId)
}
```

`productId` matches the Product's `@EntityId` property. `@Nullable` permits an absent Product to reach the explicit
business rejection; it does not make the rule optional. A typed `Id<Product>` or an explicit `@Association` can
disambiguate a different property. With `@Association("product")`, trusted message metadata can supply `product`
even when the payload has no such property. Metadata wins unless `excludeMetadata = true`; never trust caller-owned
metadata for authorization. Binding must be available before handler invocation, including prefetch and retry:
a value that a custom resolver invents only during the method body is not automatically an identified Model target.

The same rule can inject `Graph<Product>` and check `get()`. A returned validation object may carry its own
`productId`; nested `Fluxzero.assertLegal(new ProductGuard(productId))` inside the mutation joins that mutation's
reads too. Independent calls made outside a mutation remain read-only checks, not reservations of future writes.

If Product changes after a successful read but before commit, RETRY reevaluates and rejects an inactive Product;
FAIL reports the conflict. A cached starting state is allowed. A rejection on the injected starting state
alone is final. A rejection after reading other Models is evaluated once more if a commit that the cache had not seen
can have changed them.

## Read boundaries are not interchangeable

| Read during a Model mutation | Snapshot and commit protection |
| --- | --- |
| Injected `T` / `Graph<T>` | Attempt snapshot; injected values and inspected relationships are dependencies |
| Synchronous `loadGraph`, `loadCurrentGraph`, `graph.current()` on its repository/namespace | Same attempt snapshot and staged state; inspected values/relationships join its readset, including empty collections |
| Synchronous `loadModel` / `loadModels` in a helper on the same repository/namespace | Same attempt snapshot and staged state as a Graph read; the value and inspected relationships are dependencies |
| Search / `loadCurrentModelState` | Search/document read contract, not a commit dependency or an event-bound Graph |
| Historical `previous()` / `at...` | Historical view, not a current invariant dependency |

Outside mutations, ordinary Model-event reads use the event's boundary; explicit current Graph reads open a fresh
storage-verified view. Inside mutations, current shortcuts never create a second snapshot. Do not hand detached
Graphs from a separate query or earlier operation to an invariant and assume their old reads become protected.
Consumed Graph alias lookups also protect the selected mapping (including absence), canonical-ID precedence and
the selected owner's head. This includes `id()` and relation-only access. Exact-ID reads do not depend on aliases;
merely creating an unused Graph does not add a lookup dependency. `ACCEPT` retains only apply-time dependencies.

SDK rc.13 and earlier do not attach manual Graph loads or separately invoked assertion helpers to the active
readset; use direct injection there. The corrected behavior above applies after that fix. Reproduce invariants with
active/inactive/missing state, warm caches and a second writer between read and commit, not just sequential commands.

Before adding a workaround, identify the values and relationships that carry the invariant, their ID binding,
read boundary and conflict policy. `@AssertLegal`, a current read or RETRY alone does not make arbitrary I/O
transactional. The query guide at `/docs/sdk/entities/graph-search` covers document/search consistency separately.

## Cascading rules on independent Models

Use `@AssertLegal(cascade = true)` on an independent Model to guard its own mutations and known descendants.
`allowedClasses` selects payload families without requiring an unused payload argument. This opt-in does not change
ordinary aggregate/entity assertions. Read the [Java](../models/actions-java.md#guard-a-model-and-its-descendants) or
[Kotlin](../models/actions-kotlin.md#guard-a-model-and-its-descendants) guide for timing, injection, exceptions and
conflicts: an attempt using these guards upgrades ACCEPT to FAIL to protect validation reads.

For matching cascade rules on initially resolved targets or known result-bound write candidates, a new operation
selects a storage-current boundary before loading its initial state. This prevents an old child cache cursor from
hiding a changed parent. Nested checks keep the active operation's boundary and staged changes; dynamically
discovered targets also join that boundary. This does not turn an independent check into a reservation.

## Validate the current interceptor input

Use `@InterceptApply(assertCurrent = AssertCurrent.ENABLED)` to retain legality checks for the input of that
interceptor. `AssertCurrent` is in `io.fluxzero.sdk.persisting.eventsourcing`.
`DEFAULT` follows `fluxzero.interceptApply.assertCurrent` (`FLUXZERO_INTERCEPT_APPLY_ASSERT_CURRENT`): when absent,
it is enabled from `fluxzero.defaults.version=2026.10.04` and disabled for older or absent defaults versions.
An explicit annotation choice wins over the application property, which wins over the defaults version.
Use `DISABLED`, or property `false` for unconfigured interceptors, when rewriting is deliberately allowed before
checking legality. Configuration is resolved for the owning application when its helpers/plans are created.

Current immediate assertions run before the selected interceptor, inside the same commit attempt and against its
current state. The input is checked once even when it splits into several outputs or is suppressed. Every replacement
keeps its normal checks. A bare unchanged input is not checked twice in the same scope; a new instance or message
envelope receives its own checks. In A → B → C, each interceptor controls its own current input, not always A.
Payload, Message, metadata, user and custom parameter injection use that input's context. There is no combined
original/replacement parameter. Existing nested legality checks also participate.

All Model `afterHandler=true` assertions run against the complete final state of the atomic Model operation,
including every intercepted output and automatic child deletion. This includes ordinary payload, Model and nested
assertions as well as retained current-input and cascading checks. Immediate assertions still run before their own
step and see earlier staged changes. Each deferred check retains its own payload, metadata and user context;
a refusal rolls back the whole operation. Splitting an action does not introduce intermediate after-handler phases.
This boundary covers one Model operation, not separate commands or commits. Aggregate/Entity keeps its existing
handler-completion phase. These checks are pure validation and must not perform external effects.
Immediate-only Model `assertLegal` does not run after-handler assertions. Apply-only legacy paths and replay do not
start running assertions. Interceptors and assertions must remain free of external side effects.

Model assertion reads participate in the pinned commit and conflict checks. RETRY evaluates them again; an attempt
that validates a current input upgrades configured ACCEPT to FAIL, so concurrent changes cannot retain stale
permission. Other ACCEPT operations retain their behavior. S285 rules still guard effective Model mutations;
an output's Apply exception does not undo current-input checks. This requires no new Runtime protocol or Runtime
upgrade. With current-input checks disabled, no validation history or additional Model reads are retained.
