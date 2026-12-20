Use `@ProtectData` when a field must stay out of the ordinary serialized payload. Fluxzero stores the value separately
in KV, puts only a field-to-key reference in message metadata, serializes the field as `null`, and restores it for
handling. Choose `@DropProtectedData` only at the last use of a protected value.

## Independent Model events

Independent `@Model` updates also redact stored/published events, including local automatic commands, explicit
`assertAndApply`, and `@InterceptApply` replacements. Durable Model events require vault-backed references.
Unchanged restored values retain their references without recreating erased values. Reconstruction restores only
retained values; applies must tolerate erased (`null`) private data, while vault read failures fail reconstruction.
Protection does not extend to secrets copied into Model state, documents, or snapshots. JSON aliases and configured
property naming are respected; custom serializers must expose their serialized property paths.

A trusted explicit handler can derive the permitted value and apply a Model update. The update's pure
`@Apply` must persist only that safe derived value. `@LocalOnly` prevents external command dispatch, not durable Model
writes inside the handler; those events still require protected references.

## Erase protected Model data

Set `fluxzero.protectedData.manageLifecycle=true` (`FLUXZERO_PROTECTED_DATA_MANAGE_LIFECYCLE`) on the producer and
automatic Model handler. Both this setting and the independent deletion setting below default to true
from `fluxzero.defaults.version=2026.12.20` and false with older or missing versions.

### Determine the last use

- When an automatic command becomes an event, unchanged protected fields can reuse the command keys.
  The SDK supplies the final same-namespace keys per event in `CommitModels.protectedValueKeys`.
  Only those explicit keys can be linked to the exact target Models. The Runtime treats event metadata
  as opaque. An upgraded writer reports reused managed keys even with new registration disabled.
  For a case-only alias, the peer must confirm whether it uses lowercase or exact names.
  A foreign reference permits the commit and provides no retention or cleanup guarantee.
- Automatic handling releases unused inputs after final processing, including technical errors that the
  error handler returns. A no-op or a document write with `EventPublication.NEVER` can release all inputs.
  Wait for retries, callbacks, asynchronous recovery, publication prerequisites and tracker position
  acknowledgement. If recovery throws or a submitted Model commit has no confirmed outcome, retain inputs.
  Crashes and manual positions can also leave values behind. The automatic consumer does not wait for
  other consumers. They can receive `null` even on first delivery.
- The SDK takes ownership information from the original tracked command. A metadata upcaster can
  remove a field without hiding its unused key from cleanup. Split upcasts keep shared command inputs
  even when one part succeeds. There is no expiry or backfill.
- With a custom `@HandleCommand` calling `Fluxzero.assertAndApply(command)`, put `@DropProtectedData` on
  that handler at last use. The event has its own references.

### Choose permanent erasure

`fluxzero.protectedData.dropOnModelDeletion` (`FLUXZERO_PROTECTED_DATA_DROP_ON_MODEL_DELETION`) controls
the default. Use `deleteModel(id, ModelDeletionCascade.NONE, true)` to require removal at the last link.
Use `false` to retain values and give up later erasure through that Model. A later migration can
link a retained key to another Model in the same namespace. Logical deletion preserves links.
The SDK creates fresh keys. On reconnect, a storage retry can confirm a matching live value after a
command cache miss. If the key is missing the write fails. Never reuse a key in a new request.
If preparation fails before submission, the SDK requests release of the new event copies for that
attempt. It tracks new event copies across rejected attempts and confirmed duplicates. At completion,
the SDK keeps references from the accepted or uncertain attempt. The store checks ownership and
links before releasing unused copies. Cleanup failure does not invalidate an accepted commit.

Without `Fluxzero-Protected-Value-Erasure: 2`, new writes use ordinary protection and version-derived
deletes retain values. Explicit deletion with `true` requires support, including a configured override.
Upgrade every Runtime node and every writing SDK, including migration applications, before enabling
producers. A new writer refuses a same-namespace managed reference when the event store cannot
link it. Old writers omit the keys. A retry that becomes a no-op can erase values used by unlinked events.

## Resolve the drop policy

For a command, use the first declaration on the handler method or constructor, command type, then
the command package or its ancestors, nearest first. Composed annotations work at each level.
`@DropProtectedData(disabled = true)` retains inputs. A closer `@DropProtectedData` opts back in.
Custom handlers retain inputs by default. Automatic Model handling follows the managed lifecycle
above. Disabling cleanup leaves Model registration and permanent deletion intact.

Passive handlers and passive consumers ignore command and package settings. A declaration on their
own handler still applies. Events and other message types use only their own handler declaration.

For custom handlers the SDK restores, validates and invokes the handler before deleting the values.
Cleanup waits for a returned `CompletionStage`, including failure or cancellation. Validation rejection
after restoration also triggers cleanup. A retry or later consumer may receive `null`. If deletion fails,
the SDK logs the error and preserves the handler outcome. Monitor these errors for retained values.

## Model the trusted boundary

```java
public record OpenSupportTicket(
        TicketId ticketId,
        @ProtectData String rawContactAddress) {
}

@Component
final class TicketOpeningHandler {
    @HandleCommand
    @DropProtectedData
    void handle(OpenSupportTicket command) {
        String pseudonym = pseudonym(command.rawContactAddress());
        Fluxzero.assertAndApply(new TicketOpened(command.ticketId(), pseudonym));
    }
}
```

`TicketOpened` carries the typed Ticket ID and a pure `@Apply` that creates the safe Model state. The SDK resolves that target. `@Component` makes this standalone handler discoverable in a Spring application. Outside Spring, register the handler instance with the configured `Fluxzero.registerHandlers(...)` API.

The durable update, Model state, logs, results, events, and metrics must contain only a derived safe value, never the
raw protected value. Nested protection is not an arbitrary recursive scan: every segment of a nested path must itself
be annotated with `@ProtectData`.

Choose the dropping handler carefully. Another independent handler for the same message may run after it and see the
protected field as `null`. Missing protected data is controlled by `MissingProtectedDataPolicy`: handler-level
`onMissingProtectedData` overrides the consumer setting, which overrides the application default. Use `FAIL` when a
missing value must stop handling, `SKIP` when the handler should not run, `WARN` for a null-tolerant warned path, and
`HANDLE` only when passing `null` is intentional.

## Configure the application fallback before building

| Configuration | Contract |
| --- | --- |
| `fluxzero.dataProtection.onMissingProtectedData` | Case-insensitive `handle`, `warn`, `skip`, `fail`, or `default` |
| `FLUXZERO_DATA_PROTECTION_ON_MISSING_PROTECTED_DATA` | Conventional environment-variable form; `FLUXZERO_DATAPROTECTION_ONMISSINGPROTECTEDDATA` is also accepted |
| Unconfigured, blank, or application-level `DEFAULT` | `HANDLE`: invoke with missing fields set to `null` |
| `FluxzeroBuilder.onMissingProtectedData(policy)` | Explicit non-`DEFAULT` programmatic override of the property |

Resolve this through the configured `PropertySource`, not direct environment reads. Handler → consumer → application
precedence still applies; `DEFAULT` at the handler/consumer level inherits the next level rather than forcing
`HANDLE`. Set the application property before construction because the interceptor captures the fallback then.

```java
FluxzeroBuilder builder = DefaultFluxzero.builder()
        .onMissingProtectedData(MissingProtectedDataPolicy.FAIL);
```

```kotlin
val builder = DefaultFluxzero.builder()
    .onMissingProtectedData(MissingProtectedDataPolicy.FAIL)
```

To test property resolution rather than the programmatic override, supply the property on the fixture builder:

```java
TestFixture.createAsync(DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        MissingProtectedDataPolicy.PROPERTY, "FAIL")).andThen(existing)),
        protectedEventHandler)
        .whenEvent(eventWithMissingVaultReference)
        .expectError(MissingProtectedDataException.class);
```

`SimplePropertySource` is `io.fluxzero.common.application.SimplePropertySource`. Here
`eventWithMissingVaultReference` is a `Message` with a protected field-to-key reference to an absent vault entry,
not merely a payload whose field happens to be `null`. Use the reference shape from the existing restoration/deletion
test and remove its KV entry. Also test an overriding consumer/handler policy and assert whether the handler ran.
`fixture.withProperty(...)` is appropriate for properties read during a scenario, not for rebuilding this interceptor's
already captured application fallback.

## Prove sanitization, restoration, and deletion separately

A durable-event assertion with the sensitive field set to `null` proves sanitization. A capture in the trusted handler
proves restoration. Neither proves that KV was deleted.

For a deterministic deletion assertion, capture the generated KV key from the handler's `DeserializingMessage`
metadata, then inspect the fixture's public `keyValueStore()` after the action:

```java
AtomicReference<String> protectedKey = new AtomicReference<>();

@HandleCommand
@DropProtectedData
void handle(OpenSupportTicket command, DeserializingMessage message) {
    Map<String, String> references = message.getMetadata().get(
            DataProtectionInterceptor.METADATA_KEY, Map.class);
    protectedKey.set(references.get("rawContactAddress"));
    // derive and apply only safe state
}

fixture.whenCommand(new OpenSupportTicket(ticketId, "person@example.test"))
        .expectThat(fc -> assertNull(fc.keyValueStore().get(protectedKey.get())));
```

Add a second scenario whose dropping handler captures the same key and then throws. The post-action KV
assertion is still `null`. Check the value inside the handler as well to verify the timing.

## Prove later-handler visibility with the right message shape

A request such as a command selects one non-passive result handler. Registering a second ordinary `@HandleCommand`
method therefore does not prove later visibility: that second handler is not invoked. For the original command type,
make the later observer explicitly passive and allow it to handle missing protected data:

```java
AtomicReference<String> trustedValue = new AtomicReference<>();
AtomicReference<String> laterValue = new AtomicReference<>("not-called");

final class TrustedTicketHandler {
    @HandleCommand
    @DropProtectedData
    void handle(OpenSupportTicket command) {
        trustedValue.set(command.rawContactAddress());
    }
}

final class LaterPassiveObserver {
    @HandleCommand(
            passive = true,
            onMissingProtectedData = MissingProtectedDataPolicy.HANDLE)
    void observe(OpenSupportTicket command) {
        laterValue.set(command.rawContactAddress());
    }
}

fixture.registerHandlers(new TrustedTicketHandler(), new LaterPassiveObserver())
        .whenCommand(new OpenSupportTicket(ticketId, "person@example.test"))
        .expectThat(fc -> {
            assertEquals("person@example.test", trustedValue.get());
            assertNull(laterValue.get());
        });
```

Registration order is intentional in this local fixture: the dropping result handler runs before the passive observer.
This proves that a genuinely invoked later command observer cannot restore the deleted value. It is not a production
ordering guarantee between independent named consumers, which track and claim segments separately.

For the smallest framework-level proof, use a fan-out event instead. Register an `@HandleEvent` dropping handler
before a second `@HandleEvent` handler for the same protected event; events can invoke both ordinary handlers. Assert
that the first sees the raw value and the second sees `null`. This is the shape used by the SDK regression test.

Either later-handler pattern proves single-use visibility only. It does not by itself prove direct KV deletion,
pre-handler deletion timing, or failure behavior, so keep the direct KV and throwing-handler scenarios too.
