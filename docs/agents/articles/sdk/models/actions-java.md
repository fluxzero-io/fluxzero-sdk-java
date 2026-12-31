# Model commands and atomic commits (Java)

## Apply actions

Creation:

```java
public record CreateProject(@NotNull ProjectId projectId,
                            @NotNull @Valid ProjectDetails details) {
    @Apply
    Project apply(Sender sender) {
        return new Project(
                projectId, details, sender.userId());
    }
}
```

Update:

```java
public record RenameProject(@NotNull ProjectId projectId,
                            @NotBlank String name) {
    @Apply
    Project apply(Project project) {
        return new Project(
                projectId,
                project.details().withName(name),
                project.ownerId());
    }
}
```

Logical deletion:

```java
public record DeleteProject(ProjectId projectId) {
    @Apply
    Project apply(Project project) {
        return null;
    }
}
```

Returning `null` deletes the current value but still stores/publishes the update according to the model policy. Do not
use `void` for model applies.

`@Apply` compatibility checks are inferred:

- A factory without current state requires the model to be absent.
- A non-null current-model parameter requires it to exist.
- `@Nullable` allows either state.
- Use `disableCompatibilityCheck = true` only for deliberate advanced behavior.

A mismatched factory/update rejects the action with the existing functional already-exists/not-found error; it does
not silently succeed. A nullable current-state parameter expresses an intentional upsert. Disabling compatibility
checks suppresses the rejection but does not turn a create-only factory into an overwrite. The existing
`fluxzero.assert.apply-compatibility` property and its `.exception.already-exists` / `.exception.not-found` overrides
also apply to Models. Accepted historical events retain their replay logic.

Fluxzero automatically handles commands with applicable model applies. Do not add a pass-through `@HandleCommand`.
Use an explicit handler only for real orchestration:

A deliberate `@LocalOnly` boundary requires a real local handler, for example a self-handling `@HandleCommand`
that invokes `Fluxzero.assertAndApply(this)`. LocalOnly prevents external fallback; it does not make automatic
Model handling local. The same rule holds in both fixture modes. See `/docs/sdk/messages/local-only` for the recipe.


```java
@HandleCommand
CompletableFuture<Void> handle(ImportProject command) {
    // Orchestrate external work, then execute one model commit.
    return Fluxzero.assertAndApplyAsync(command);
}
```

Fluxzero commits automatically. Only when a later step in the same handling context must force an already produced
automatic Model commit to durability, use `Fluxzero.commit()` and compose on its returned `CompletableFuture<Void>`.
It is a release of the existing commit, not another mutation path: repeated calls share its completion, automatic
commit remains enabled, and a context without pending changes completes without Runtime transport. Do not call or wait
on it inside `@Apply`; the apply has not returned its change yet.

## Property-qualified alias mutation targets

Enable `fluxzero.model.aliasTargets=true` (or defaults version `2026.10.18`+) only after SDK and Runtime both support
identity-selection version 1. Explicit false retains compatibility behavior; an absent defaults version keeps it off.
Both upgrade orders preserve existing operations. Unsupported Runtime peers reject enabled identity operations before
sending them. Generic loads remain primary-ID-first.

For Model commands, explicit Graph/association/typed-ID bindings and the declared primary-ID property take priority.
A present null ID is invalid, not an alias fallback. Otherwise, properties named like actual `@Alias` properties
select alias-only, with their alias affixes. Validate the selected property, not just the flattened alias set.
Multiple alias fields and collection values must agree on one owner; no fanout. All absent permits result-directed
creation with a valid new primary ID and all selectors matching. Mixed found/absent updates the found owner and
requires the final value to match all selectors. Fully matched aliases may change or disappear, including deletion.
An explicit ID plus alias data remains an ordinary update.

Alias ownership and canonical head observations are checked atomically. RETRY reselects and repeats assertions;
ACCEPT rejects a changed selection instead of applying an old decision to another owner. Persisted canonical alias
bindings protect replay, including alias-selected dependencies. See the human updating-entities guide for an example.

## Assertions and interceptors

Expected business refusals must be `FunctionalException` subclasses, not `IllegalStateException`,
`IllegalArgumentException`, Kotlin `require`/`check`, or an undefined application error constant. Use
`IllegalCommandException` for an invalid domain action, `UnauthorizedException` for an authorization refusal, and
Bean Validation for malformed input. These distinguish an expected refusal from a technical failure.

```java
public record RenameProject(@NotNull ProjectId projectId,
                            @NotBlank String name) {
    @AssertLegal
    void assertOwner(Project project, Sender sender) {
        if (!project.ownerId().equals(sender.userId())) {
            throw new UnauthorizedException("Not allowed to rename project");
        }
    }

    @InterceptApply
    Object ignoreNoChange(Project project) {
        return project.details().name().equals(name)
                ? null : this;
    }

    @Apply
    Project apply(Project project) {
        return project.withDetails(
                project.details().withName(name));
    }
}
```

Returning `null` from `@InterceptApply` suppresses that update. Assertions, interceptors and applies may inject every
direct target and related ancestor resolved for the action. They must not perform nested model writes.

A singular Model-returning `@Apply` may update an injected parent or further ancestor through the existing `@Parent`
relation. A directly supplied write-target ID keeps precedence; when none exists, the selected ancestor supplies the
write identity without duplicating its ID in the command. Merely injecting an ancestor does not update it. Selection
uses the pinned state before applying the changes, so a command may delete a child and update its parent atomically.
Ambiguous ancestors must be qualified with `@Association("parentPath")`; replay retains the corresponding dependencies.
An update that needs an ancestor which does not exist is refused with "Not found."; a nullable parameter receives `null`.
An update is refused with an `IllegalStateException` if a matching method declares a parameter that nothing can supply,
such as a `UUID`, or a service without a `ParameterResolver` in a method of the Model. A payload method that declares a
parameter of an application type without a value is skipped.

A nullable read-only Model parameter also accepts a null identifying property, such as an optional enclosing
folder ID. Both a missing Model at a non-null ID and a null reference inject null there. A write target still needs
a non-null identity; nullable read support does not turn invalid writes or ambiguous ancestors into silent absence.

For `@AssertLegal`, a rule whose Model parameter is not nullable is skipped when the identifying property is null,
just as when the Model does not exist. Validate the property itself when the reference is mandatory. A non-nullable
Model parameter of an `@Apply` still rejects a null identity.

With current-input checks disabled, interception selects the payloads to which assertions apply:

| Interceptor outcome | Assertions and application |
|:--------------------|:---------------------------|
| Retain the payload | Its matching immediate `@AssertLegal` methods run before `@Apply` |
| Suppress the payload | Neither its assertions nor its apply methods run |
| Replace the payload | Only the replacement's matching assertions and apply methods run |
| Split the payload | Each part's immediate assertions and apply run in order; later parts see earlier changes |

## Map a command to its stored event

`@InterceptApply(input = InterceptedInput.PUBLISH)` on a command returns the event to store and also publishes the
command, without storing it. The command needs no `@Apply`; the interceptor may inject Models, `Graph`, `Message`
and `User` to look up or compute what the event needs.

```java
record RegisterCard(WalletId walletId, String cardNumber) {
    @InterceptApply(input = InterceptedInput.PUBLISH)
    CardRegistered toEvent(Wallet wallet) {
        return new CardRegistered(walletId, lastFour(cardNumber), wallet.cards().size() + 1);
    }
}
```

- The replacements are asserted, applied, stored and published; the command is published once, before them, in the
  same commit. Several replacements are allowed, including staged `Graph` changes, and they may create or delete
  the Model.
- Nothing extra is published when the interceptor returns `null` or when the replacements change no Model.
- Such an interceptor returns only the replacements. Returning the command itself or another update of its type
  (alone or in a list), and use on a legacy `@Aggregate` fail with `IllegalStateException`.
- Without `input` (default `DISCARD`) the replaced command is neither stored nor published. Do not combine a list
  return with a publish-only `@Apply` to get this effect.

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


## Guard a Model and its descendants

Put a shared rule such as “a closed project cannot change” on the Project itself. Opt in explicitly with
`@AssertLegal(cascade = true)`; ordinary assertions do not propagate automatically.

```java
@Model
public record Project(@EntityId ProjectId projectId, boolean closed) {
    @AssertLegal(cascade = true)
    void assertOpen() {
        if (closed) {
            throw new IllegalCommandException("This project is closed.");
        }
    }
}

@Model
public record Task(@EntityId TaskId taskId, @Parent ProjectId projectId, boolean completed) {}

public record CompleteTask(TaskId taskId) {
    @Apply
    Task apply(Task task) {
        return new Task(task.taskId(), task.projectId(), true);
    }
}
```

`ProjectId extends Id<Project>` and `TaskId extends Id<Task>` provide the relation types. Updating a Task now checks
its Project without repeating the rule on CompleteTask. A separate LineItem with `@Parent TaskId taskId` inherits
that check too. The Project's own changes are checked as well: closing an open Project succeeds, changing it again
fails. Use a functional exception for a business refusal and keep its customer-facing message free of IDs.

### Select payloads and retain injection

A no-arg method covers all effective mutation payloads. Add a typed payload parameter to select that payload family,
or use `allowedClasses` when the method does not need the payload. Classes and interfaces match assignable types:

```java
@AssertLegal(cascade = true, allowedClasses = ProjectChange.class)
void assertChangeAllowed(User user) {
    // ProjectChange is an application-defined interface implemented by the guarded commands.
    // Perform the same domain/authorization check for this Project and its descendants.
}
```

Normal User, Message, Metadata, Model/Graph and custom parameter injection remains available. `allowedClasses`
and typed payload selection both apply; neither a User-only nor a no-arg signature requires a dummy payload parameter.
The filter applies to the Model's own changes too. Choose an unrestricted rule for a general lock; a narrow payload
filter deliberately leaves other actions outside that rule. Interceptors select the effective payload: suppressed
updates have no effective mutation; replacements/splits use their resulting payloads. Enabled current-input checks run separately before interception. Automatic child deletion uses
the effective command that caused the deletion for assertion selection and injection.

### Deliberate exceptions

For a relation that must not inherit the parent's rules, declare
`@Parent(validateAncestors = false) ProjectId projectId`. This stops that route for the child and its entire subtree.
Local checks and checks from other enabled parent routes still apply. Deletion ownership and search propagation are
independent settings; `validateAncestors` is SDK policy and is not persisted on the relationship.

For one particular mutation, use an Apply override:

```java
public record CorrectTaskStatus(TaskId taskId, boolean completed) {
    @Apply(ancestorValidation = AncestorValidation.DISABLED)
    Task apply(Task task) {
        return new Task(task.taskId(), task.projectId(), completed);
    }
}
```

This exempts only that mutation from inherited cascading assertions. Payload assertions, the Task's own assertions,
and other mutations in the same commit remain active. `DEFAULT` inherits an earlier Apply override for the same
result, or enables validation when none exists. `ENABLED` replaces an earlier `DISABLED` during payload-then-Model
Apply composition; it cannot reopen a `validateAncestors = false` relationship. An exception to Project's own rule
belongs in its rule/payload selection, not in this inherited-validation override.

### Timing, multiple parents and conflicts

Checks use the state before each effective update, including earlier updates in the same atomic operation.
`afterHandler = true` uses the complete final state instead. For result-bound creation, moves and multi-Model applies,
new routes and the final Apply policy can only be known after the pure apply returns; their immediate checks still
use the logical before-state. Applies and assertions must remain deterministic and free of external effects.
`Fluxzero.assertLegal` runs the applies in memory too, so it also checks the routes that only their result reveals,
and then drops that result. It checks the rules of every Model that the command names, also when an Apply disables them.
Event replay does not run assertions.

A rule with a higher `priority` runs first, also when it cascades. With the same priority, cascading rules run first,
then the rules in the command, then the other rules on the Model. A route that only the result reveals, such as the
parent of a child that the command creates, is checked after the immediate rules in the command. Rules with
`afterHandler = true` are ordered in the same way among themselves, for each update. Checks that an interceptor
retains with `assertCurrent` run before that interceptor, so before the cascading rules.

When initially resolved targets or known result-bound write candidates have matching cascading rules, the operation
opens a storage-current read boundary before loading its initial state. A cached child's cursor alone cannot prove
that its parent is current. Checks inside an existing operation retain its pinned boundary and staged changes;
targets discovered later also join that boundary. A standalone `assertLegal` remains a check, not a reservation.

Every enabled, locally known parent route participates, through all descendant levels. Shared ancestors are checked
once per effective update/phase. A move checks both the old and the new route; deleting or detaching a child cannot
escape its old parent's rule. Direct Graph mutations and automatic deletions participate too. A missing parent value
has no instance rule to execute and stops that route; this feature does not itself require parents to exist.

Read ancestors join the commit's pinned read boundary and conflict dependencies, including absence. `RETRY` reloads
and reruns the rules; `FAIL` rejects a conflict. When cascading validation participates, configured `ACCEPT` becomes
`FAIL` for that attempt so a concurrent close cannot silently retain stale permission. Choose `RETRY` when automatic
reevaluation is desired. Unrelated commits retain their configured policy.

### Scope and cost

This is SDK-side domain logic. It needs the relevant Model classes and the entire parent route in the executing
application; it cannot run assertions from unavailable code or protect mutations made by an older/unaware writer.
Deploy the rule to every application that writes the protected scope. Code/annotation changes take effect in that
writer immediately without rewriting stored relationships. No additional Runtime feature or wire field is required;
the existing Model protocol and its atomic conflict validation remain prerequisites.

With no reachable cascading rules the SDK keeps the ordinary mutation path and adds no ancestor loads or relationship
queries. Matching rules follow relevant parent routes upwards, reuse loaded values and deduplicate shared ancestors;
they never scan all descendants to validate one child change. Payload filters and disabled routes are checked before
loading additional Models. The cost of active rules includes the required ancestor reads and your assertion code.

## Combine payload and Model handlers

Keep action-specific handlers on the payload. Put genuinely cross-cutting state behavior on the Model when several
payload types share it. Fluxzero evaluates the payload phase before the Model phase for each annotation family:

1. payload `@InterceptApply`, then Model `@InterceptApply`;
2. immediate `@AssertLegal` rules by `priority`; at equal priority `cascade = true` rules, then payload, then Model;
3. all payload `@Apply` results, then all Model `@Apply` results;
4. immediate `cascade = true` rules of parents that only the apply reveals, against the state before the apply;
5. `afterHandler = true` assertions, in the order of step 2.

A Model's own `@AssertLegal`, `@InterceptApply` and `@Apply` methods take part in a payload when the payload
identifies that Model (a property named after its `@EntityId`, a typed `Id`, or the single `@Association` property
through which the payload's own handlers inject it) and a selected handler names the Model as its single `@Apply`
result or as an injected parameter. This holds with a plain or a typed ID and whether or not the Model class is
registered, so live handling and replay use the same methods in every application.

An update can also change a Model that the payload does not identify: a parent that an `@Apply` method injects, a Model
that the payload addresses through several associations, or a Model in a collection or dynamically typed result. Each
such Model then runs its own methods for that payload once the apply has returned: `@AssertLegal` rules against the
previous value when it existed, its own `@Apply` on the returned value, and `afterHandler` rules on the result, all before
the commit. Its own `@InterceptApply` does not run. The other methods can inject the Models that the payload
identifies, as they are after the payload's applies.

`@AssertLegal(priority)` orders assertions across payload, Model and parents but only within a phase; `@InterceptApply`
and `@Apply` have no priority. Model applies receive the complete intermediate state produced by all
payload applies. This lets an instance Model apply finalize a newly created Model and makes multi-Model finalization
independent of Model-handler iteration order. Both phases are reduced to one atomic `Change` per Model ID. Static Model
applies remain valid; an independent static creation factory is used only when the payload did not already create its
target. Keep every phase pure and deterministic because live handling, retry, rebase and replay share this route.

## Recursive Model assertions

Return a validation object (or collection) from `@AssertLegal` to run its matching checks recursively. The original
payload, metadata, user and application resolvers remain available; injected Models use the pinned commit boundary
and count toward RETRY/FAIL dependencies. ACCEPT rebase and replay do not rerun assertions.

Model references are selected per parameter: first from the nested validator, then enclosing validators, and finally
the triggering payload. A returned `RemainingItem(otherItemId)` therefore validates that other item; a reference-less
validator returned by it inherits that selection. Explicit nulls and empty collections do not fall back. Explicit
`@Association` metadata retains its normal precedence for that parameter without replacing unrelated selections.
Ancestors are resolved from the selected references. The original command remains available as a payload parameter.

Returned objects are traversed in the returning method's before/after phase. Annotated fields and record components
delegate in both phases; their nested methods determine timing, not `afterHandler` on the field. Use a field for a
validator shared across phases: a no-arg assertion method is not called again after apply. `Fluxzero.assertLegal`
skips the after phase. Nulls are ignored; collection order is preserved. Identity-based cycle detection visits
an object once per payload or Model assertion phase; nesting beyond 256 levels fails. Direct accessor methods remain
eligible even when their return value has already been traversed.

## Multi-model commits

One payload can read and update unrelated models:

```java
public record ReserveStock(
        OrderId orderId,
        InventoryId inventoryId,
        int quantity) {
    @AssertLegal
    void assertAvailable(Inventory inventory) {
        if (inventory.available() < quantity) {
            throw new IllegalCommandException("Insufficient stock");
        }
    }

    @Apply
    Order apply(Order order) {
        return order.reserve(quantity);
    }

    @Apply
    Inventory apply(Inventory inventory) {
        return inventory.reserve(quantity);
    }
}
```

The SDK loads all targets at one state boundary and commits their events, direct documents, snapshots and relationship
deltas as one model commit. The event is globally published once.

Typed IDs resolve automatically. If two payload properties refer to the same model type, qualify the model parameter.
One parameter of one Model type may stay unqualified when the payload has a property named after the Model's ID field;
it then uses that property, and the other parameters keep their `@Association`. For example:

```java
@Apply
Account apply(@Association("sourceId") Account source) {
    return source.debit(amount);
}
```

## Dynamic write targets

A variable set of existing children can be updated by returning Models read from an injected Graph. For a `Child`
with `childId`, `@Parent RootId rootId` and an integer `value`:

```java
record IncrementChildren(RootId rootId) {
    @Apply List<Child> apply(Graph<Root> root) {
        return root.childModels(Child.class).stream()
                .map(child -> new Child(child.childId(), child.rootId(), child.value() + 1)).toList();
    }
}
```

The SDK retains each inspected Model's own revision; the children need not share a revision or sequence number.
The values must come from this evaluation's tracked Graph, not a detached search result or arbitrary current-state read.
An identity not read in the evaluation remains a new create-if-absent target, never a blind overwrite.
A collection or dynamically typed Model result may also create an identity already found absent by a nullable
Model parameter in an assertion or interceptor. That read retains its absence or deletion revision for conflict
checking; a concurrent creation cannot be blindly overwritten. Reading an existing Model in an assertion or
interceptor alone does not make it writable. Existing results still need a resolved write target or a tracked Graph read.

Return the deleted Graphs to delete a variable set of Models:

```java
record DeleteChildren(RootId rootId) {
    @Apply List<Graph<Child>> apply(Graph<Root> root) {
        return root.children(Child.class).stream().map(Graph::delete).toList();
    }
}
```

All returned changes commit atomically under one event, the update itself, and an empty result publishes nothing.
Return a Graph changed with `graph.update(...)` to store a new value. A Graph that was not changed contributes nothing.
Declare `List<Graph<?>>` to change several Model types, or `List<Object>` to mix Models and Graphs.

Each changed Model stores its resulting value, so rebuilding one of them does not run
the apply again. With a Runtime that does not support stored results it does, and then every application that rebuilds the
Models needs an SDK version that supports Graph results from `@Apply`.

When an `@Apply` uses more than the update and its own Model, the commit also stores the resulting value with the event,
and rebuilding takes that value. See `sdk/entities/apply` for what counts, and for older Runtimes.

To run an update’s own handlers, return the payload from an `@InterceptApply` method. Returning the result of
`graph.apply(payload)` is unsupported. Use an ordered collection of ordinary command payloads when each child operation
deserves its own domain command; later parts see earlier staged changes and all parts commit atomically.
The commit shares a commit ID, not one Model revision or state index.
Each stored event retains its exact commit substep during replay, including when a later part updates the same Model
again. A cold reader reconstructs the same state as the writer after the commit.
This also applies to ancestors created by earlier parts of the same commit, even when no Model history existed before it.
Each part's assertions see earlier staged changes too, including removed child memberships. If a validation needs
the pre-deletion collection, put its command before the Graph deletions in the returned collection. A later
validation failure rolls back the whole commit; reordering does not turn the parts into separate transactions.
RETRY rereads the selected graph and reevaluates the operation on a conflict. Do not add manual `previousValues` fields
to compensate for lost revisions; historical inspection through `previous()` requires `EVENT_SOURCED`.

## Batch-local command consistency

Automatic model commands in one tracking batch and ordered routing segment have read-your-writes. A later command sees
an earlier staged model update, including changed parent and ancestor relations, before the earlier commit completes.
When their read/write sets overlap, the later command waits for the predecessor's durable result and is then
reevaluated against canonical state before committing. A Model command that consumed provisional state is reevaluated
after its predecessor settles, including when that predecessor is rejected during reevaluation; its own assertions
then determine its result. This does not suppress commit transport failures. An ordinary handler only sees stored state:
it waits for earlier changes of what it loads. Unrelated Model chains remain parallel.

A command rejected during validation does not fail independent commands in that batch, including deferred commits.
Each command retains its own commit/result outcome. A real outer batch abort still stops pending batch work;
this cannot roll back a commit already accepted by storage.

Do not treat this as one transaction across commands: each command retains its own atomic commit, result and conflict
policy. Different consumers or routing segments have no implied ordering; configure a shared consumer and routing key
when that order is a domain requirement.

## Testing

Cover model behavior through commands and observable results:

```java
TestFixture.create()
        .givenCommands(
                new CreateProject(projectId, details))
        .whenCommand(
                new RenameProject(projectId, "New"))
        .expectEvents(
                new RenameProject(projectId, "New"))
        .expectThat(fluxzero ->
                assertEquals(
                        "New",
                        Fluxzero.loadModel(projectId)
                                .get().details().name()));
```

For relationship and persistence changes, also cover direct search, modelstream reconstruction, logical/hard deletion,
event-boundary injection and a real runtime integration flow.

## Discovery and command ownership

Spring discovers Models, applies that return a Model or its member, and interceptors within the application's
component-scan scope and registers tracked prototypes. A member-returning command with an untyped owner ID is left out
when a scanned `@Aggregate` holds that member too. Keep one application responsible for each command; scanning the same write behavior in
two applications with distinct consumers can execute it twice. Read-only applications should narrow registration or
set `fluxzero.model.automaticHandling=DISABLED` (`FLUXZERO_MODEL_AUTOMATIC_HANDLING`), accounting for explicit Model/apply
overrides. The Model type index enables state discovery, not automatic command ownership in every reader.

Put `@Consumer` on the self-applying command or its package when an explicit group is needed. Otherwise the configured
unconfigured-handler policy applies; package grouping requires its configuration/defaults-version opt-in. It is not an
unconditional default for all applications. A consumer on a separate Model class does not transfer automatically to
self-applying command classes. A non-passive command handler registered in the same application and effective
namespace reserves its declared command types: automatic handling skips them, so call `Fluxzero.assertAndApply` from
the handler when a Model update is wanted. Registration reserves the types even when a `@Stateful` handler has no
matching instance or its consumer type filter excludes the command. Cancellation releases that registration's
reservation. Passive handlers do not reserve commands. A null namespace inherits the application's namespace;
explicitly naming that namespace is equivalent, and the application's namespace need not be `public`.
Disable the command's automatic entry point when its explicit handler runs in another application.

See the [complete handling examples](https://fluxzero.io/docs/fluxzero-2-deep-dive#automatic-command-handling-and-existing-handlers).

Only non-null, non-blank alias values participate; empty collections are ignored. At least one effective alias
selector is required. A present null primary-ID property remains an error and never falls back to aliases.
Upgrade all SDK readers of these Model events before enabling alias targets: canonical replay bindings require
the new reader implementation, even when that reader retains the compatibility selection default.
