Use `@InterceptApply` only when a command must be replaced, normalized or split before application. Ordinary
business refusals belong in `@AssertLegal`, and ordinary state transitions in `@Apply`. With current defaults the
input's immediate legality checks run before its interceptor; the replacement has its own checks.

## Return contract

An interceptor may return:

| Result | Effect |
| --- | --- |
| the original update | continue unchanged |
| a replacement with another payload type | restart interception for the replacement type |
| a replacement of the same payload type | continue with that replacement without invoking the same interceptor again |
| `null`, `void`, empty `Optional`, empty collection/stream | suppress this update |
| `Optional`, collection, or stream | emit zero or more updates in order |

Fluxzero recursively inspects a transformed value when its payload type changes. It does not repeatedly invoke an
interceptor merely because a new instance of the same payload type was returned. Avoid type cycles such as A rewriting
to B while B rewrites back to A.

## Rewrite or suppress

```java
record ChangeLabel(ItemId itemId, String label) {
    @InterceptApply
    Object normalizeOrSuppress(Item current) {
        String normalized = label.strip();
        if (normalized.equals(current.label())) {
            return null;
        }
        return new RecordLabelChange(itemId, normalized);
    }
}
```

Because `RecordLabelChange` is another payload type, the replacement goes through matching `@InterceptApply` methods
for that type, then `@AssertLegal`, then `@Apply`. A same-type normalized replacement proceeds directly to legality
and apply handling. Do not perform the state mutation in the interceptor.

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
permission. Other ACCEPT operations retain their behavior. The ordinary rules still guard effective Model mutations;
an output's Apply exception does not undo current-input checks. With current-input checks disabled, no validation
history or additional Model reads are retained.

## Expand one accepted update

```java
record ApplyLabels(ItemId itemId, List<String> labels) {
    @InterceptApply
    List<RecordLabelChange> expand() {
        return labels.stream()
                .map(String::strip)
                .distinct()
                .map(label -> new RecordLabelChange(itemId, label))
                .toList();
    }
}
```

Expanded updates run their matching immediate assertions and apply methods sequentially in encounter order in the
same loaded Model/member context; later updates observe state
produced by earlier ones. This gives one Model update batch, part of one atomic Model operation when they remain payload updates; separately routed Messages and external effects have their own boundaries.

## Parameter and side-effect rules

Interceptor parameters can include current member/root/ancestor entities, the update when declared on the entity side,
metadata, message, time, and user context. For Models, a required current-Model parameter refuses an absent Model; use `@Nullable` only when the
transformation deliberately handles creation. Do not infer this from legacy Entity/member matching, where an
absent non-null target can skip the method.

Use injected Model or Graph state to decide the transformation. Keep interceptors free of dispatches, configuration
reads and external effects. Use a post-commit event handler for those effects. Prefer `EventPublication.IF_MODIFIED` over a custom
no-change interceptor when equality-based event suppression is sufficient.

Test the original input through the command/update boundary and assert the exact final events and state. A direct call
to the interceptor does not prove recursive transformation, legality ordering, member routing, or persistence.
