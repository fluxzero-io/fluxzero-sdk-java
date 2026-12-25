Use `ApplicationProperties` at the application configuration boundary for deploy-specific URLs, timeouts, feature switches, and credentials. Import the SDK class from exactly this package:

```java
import io.fluxzero.sdk.configuration.ApplicationProperties;
```

The supported symbol is `io.fluxzero.sdk.configuration.ApplicationProperties`. Reject the observed wrong imports `io.fluxzero.common.ApplicationProperties` and `io.fluxzero.common.application.ApplicationProperties`, as well as other guessed SDK, Spring, or application-local lookalikes; they are not substitutes for the SDK property source used by `TestFixture.withProperty(...)`.

Resolve raw strings into a small typed settings value when parsing is needed. A local integration command/query can
load that value through `ApplicationProperties` at its handler boundary; a settings bean or injected API gateway is
not required. Do not read environment variables or application properties from `@Apply` methods or throughout domain
code. Require an absolute HTTP(S) URI before constructing an outbound request.

## Choose the accessor deliberately

```java
String optionalLabel = ApplicationProperties.getProperty("processor.label");
String timeout = ApplicationProperties.getProperty("processor.timeout", "PT5S");
String captionUrl = ApplicationProperties.requireProperty("processor.caption.base-url");
```

- `getProperty(name)` returns `null` when the property is absent.
- `getProperty(name, defaultValue)` uses the default only when the property is absent.
- `requireProperty(name)` throws `IllegalStateException` when the property is absent.
- The required accessor is `requireProperty`, not `require`.

An empty string is present: neither the default-value overload nor `requireProperty` rejects it. Validate non-blank text and parse URLs, durations, and numbers at the configuration boundary so startup fails with a useful error. Typed helpers such as `getBooleanProperty(...)` and `getIntegerProperty(...)` are available when their conversion rules match the contract.

Property-style keys also map to conventional environment-variable names. For example, `processor.caption.base-url` can be supplied as `PROCESSOR_CAPTION_BASE_URL`; the normal precedence rules from the configuration overview still apply.

<a id="inject-typed-settings"></a>

## Load typed settings at the integration boundary

Keep parsing in one place:

```java
public record ProcessorSettings(
        URI captionBaseUrl,
        URI artworkBaseUrl,
        Duration timeout) {

    public static ProcessorSettings load() {
        return new ProcessorSettings(
                requiredUri("processor.caption.base-url"),
                requiredUri("processor.artwork.base-url"),
                Duration.parse(ApplicationProperties.getProperty(
                        "processor.timeout", "PT5S")));
    }

    private static URI requiredUri(String name) {
        String value = ApplicationProperties.requireProperty(name);
        if (value.isBlank()) {
            throw new IllegalStateException("Property for %s is blank".formatted(name));
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Property for %s is not a valid URI".formatted(name), e);
        }
        String scheme = uri.getScheme();
        boolean http = "http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme);
        if (!uri.isAbsolute() || uri.isOpaque() || !http
                || uri.getRawAuthority() == null
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException(
                    ("Property for %s must be an absolute HTTP(S) base URL "
                    + "with a host and without a query or fragment").formatted(name));
        }
        return uri;
    }
}
```

This processor setting deliberately accepts a base path such as `https://processor.test/api`, but rejects relative,
opaque, or hostless values and rejects query/fragment suffixes because operation paths are appended later. If a
different setting represents a complete request URI, define and test that separate contract rather than weakening this
base-URL parser.

Call `ProcessorSettings.load()` from the local integration handler or its shared request-construction helper, using
the active application's property source. Keep operation behavior in named commands/queries; see
`/docs/sdk/web/outbound-requests`. Validate the same settings during bootstrap when startup must fail on bad
configuration. Do not store application-specific settings in a process-global static field: that bypasses subsequent
fixture overrides and can mix configurations from different Fluxzero instances.

For existing Spring components that already use constructor injection, a settings bean remains an option:

```java
@Configuration
class ProcessorConfiguration {
    @Bean
    ProcessorSettings processorSettings() {
        return ProcessorSettings.load();
    }
}

@Component
final class ProcessorGateway {
    private final ProcessorSettings settings;

    ProcessorGateway(ProcessorSettings settings) {
        this.settings = settings;
    }
}
```

Both routes keep configuration outside replayable domain behavior. Constructor injection is an option for existing
components, not a prerequisite for an external interaction.

## Override properties in TestFixture

`TestFixture.withProperty(name, value)` adds a fixture-scoped string property. A non-null value is converted with `toString()`; passing `null` removes the fixture override and may reveal a lower-precedence source instead of masking it.

Test the mapping from raw properties to typed settings:

```java
TestFixture.create()
        .withProperty("processor.caption.base-url", "https://caption.test")
        .withProperty("processor.artwork.base-url", "https://artwork.test")
        .withProperty("processor.timeout", "PT1S")
        .whenApplying(fc -> ProcessorSettings.load())
        .expectResult(new ProcessorSettings(
                URI.create("https://caption.test"),
                URI.create("https://artwork.test"),
                Duration.ofSeconds(1)));
```

Keep the missing-required case independently falsifiable:

```java
TestFixture.create()
        .whenApplying(fc -> ApplicationProperties.requireProperty(
                "example.missing.required-property"))
        .expectExceptionalResult(IllegalStateException.class);
```

Also reject each malformed URL shape independently:

```java
for (String invalid : List.of(
        "/relative",
        "http:jobs",                        // opaque
        "http:/jobs",                       // no authority/host
        "ftp://processor.test/api",           // unsupported scheme
        "https://processor.test/api?tenant=a",// query not allowed on a base
        "https://processor.test/api#section")) {
    TestFixture.create()
            .withProperty("processor.caption.base-url", invalid)
            .withProperty("processor.artwork.base-url", "https://artwork.test")
            .whenApplying(fc -> ProcessorSettings.load())
            .expectExceptionalResult(IllegalStateException.class);
}
```

Test a local integration through `whenCommand(...)` or `whenQuery(...)`, with `withProperty(...)` supplying its
configuration and a remote web handler supplying the response. Register only that remote stub. The property tests
above prove parsing; the integration test proves the actual operation without mocking an API-service bean. If a
standalone production handler deliberately uses constructor injection, construct it with explicit settings instead.

## Live property lookups

Run static lookups, refresh and diagnostics in the intended Fluxzero context. Outside handlers,
use `app.execute` or `app.apply`. Without a current or global instance, refresh returns false and
reload metrics are empty.

Set `fluxzero.config.locations` (`FLUXZERO_CONFIG_LOCATIONS`) to an ordered list, for example
`/config/secrets.properties,watch:/config/app.json,watch:optional:/config/site.json`.
Plain paths and `optional:` files are startup snapshots. Only `watch:` paths are live. Classpath
entries stay fixed. Later entries win. Reject duplicate local paths when watching files.
Use a single live location list per SDK instance. When composing a `DefaultPropertySource` or
`FluxzeroAdditionalPropertiesSource` with `andThen`, fixed sources keep their positions.
For a custom map without a file layer, place the files before that map and preserve its isolation
from JVM properties and environment variables. A second independent live list fails at startup.
The SDK configures components from one validated startup snapshot, including watched files
from custom or reused sources. Subsequent refreshes change lookups and leave built components
intact. The initial `fluxzero.defaults.version` stays fixed for lookups and placeholders.
Required files must load at startup. An optional watched file may be absent in an accessible parent.
Reject invalid watched files at startup. During operation, only confirmed deletion of a
`watch:optional:` file reveals the lower layers. Retain the last accepted values on other failures,
including loss of the parent. Publish complete files by atomic replacement.
Group related changes in one file. Use the same placeholders in fixed and watched files.
With `region=eu`, `$${region}` yields `$eu`. Use `${key:fallback}` for a default.
Missing properties are allowed. By default, an unresolved placeholder in a watched
declaration rejects the file. For templates such as `Hello ${customer}`, set
`fluxzero.config.failOnUnresolvedPlaceholders=false` (`FLUXZERO_CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS=false`)
at the source supplying the list. This startup setting applies to all watched files in
that list. Lookups still resolve known values. A value with any unresolved placeholder
retains its entire original text.
Explicit `ApplicationProperties.substituteProperties` always requires resolved keys.
A directly installed `FluxzeroAdditionalPropertiesSource` still returns raw values.

Use regular files in a stable trusted parent. A relative `name -> alias/name` through a second
relative link `alias -> version` works with secure directory access. Use single local names and a
regular leaf. Fill the immutable sibling directory before swapping the alias. Only subscriptions
using that alias are rechecked. Other link layouts are rejected. A swap does not make multiple files one transaction.

Resolve `fluxzero.config.maxFileBytes` (`FLUXZERO_CONFIG_MAX_FILE_BYTES`, default 1048576) and
`fluxzero.config.maxConcurrentReads` (`FLUXZERO_CONFIG_MAX_CONCURRENT_READS`, default 8)
before opening the files. Use positive integers from environment, JVM or classpath settings, or
the custom source supplying the list. Invalid limits fail watcher initialization. Listed files
cannot raise their own limits. Static files are exempt from the byte limit. Each watcher's
concurrency limit covers reading and hashing, excluding callbacks. For a standalone watcher,
use `FileWatcher.Limits` in `FileWatcher.Settings`.

Accept or reject each live file as a unit. Concurrent changes may be validated together and retried
individually if necessary. Validate the spellings accepted by custom property decorators,
including any environment-variable aliases.
Keep decryption at the original lookup boundary when decorating a source. Omit removed properties. Duplicate keys, JSON property values
of `null` and decryption failures reject the entire revision. Keep consumer-specific rules out of `FileWatcher`.
A valid partial write cannot be distinguished from a complete replacement.

`FileWatcher` uses shared parent notifications and no periodic check by default. Some JDKs poll
directory metadata. Choose `fluxzero.config.watchMode=FILE` (`FLUXZERO_CONFIG_WATCH_MODE`) to read only
named files. `fluxzero.config.refreshInterval` (`FLUXZERO_CONFIG_REFRESH_INTERVAL`) is the sole polling
interval in FILE mode and during fallback (default PT10S). With working directory notifications it
enables extra verification. Changes between checks can coalesce. The interval sets no activation deadline.
Invalid modes or durations warn and select FILE with the defaults.
A rejected timer preserves initial delivery and manual refresh. `ApplicationProperties.refresh()` checks
only this application's watched property files. A matching digest skips reapplication. Restoring
directory notifications rechecks every registration in that directory. A broken projection is
unavailable, even for an optional file. Only removal of the logical path removes that override.

Restart for the defaults version, bootstrap choices, watch settings and values captured during
construction. Placeholders also see the startup defaults version. Preserve wrapper precedence with
`PropertySource.Decorator`. Enable `watch:` only for processes with a supporting SDK. Before rollback,
restore plain paths for older SDKs that interpret the prefix as part of the filename.

### Watch a separate document

Use `app.watchFile(path, callback)` for files with application-specific structure and validation.
Parse `FileWatcher.FileRefreshed.contents()` directly. Validate the entire candidate before replacing
one immutable settings object in an application-scoped `AtomicReference`. Read it once per operation.
A callback exception rejects delivery. It cannot undo side effects or fail application startup by
itself. For an optional file, initialize a safe fallback and restore it on `FileWatcher.FileRemoved`.
For a required file, throw on removal. After registration, cancel and fail startup if
`subscription.lastUpdate()` is absent or `appliedRevision()` is zero.

Use `app.watchFile` to bind callbacks to that instance, independent of the caller's SDK request context.
A standalone `FileWatcher` has no owner and uses the current thread's logging policy by default.
Callbacks run serially per registration and can
overlap across subscriptions. The returned `WatchedFile` has `refresh()`, nonblocking `requestRefresh()`,
`lastUpdate()` and `cancel()`. Cancellation discards queued checks without waiting for running callbacks.
The SDK closes its shared watcher on shutdown. Close independently created watchers before their scheduler.

### Diagnose a failed reload

`WatchedFile.lastUpdate()` records delivery. `ApplicationProperties.reloadMetrics()` reports activation
after validation across property layers. Compare received and applied revisions per one-based source,
and compare scheduler times. File modification time is advisory. Reading these snapshots is local.
Never log file data, digests or parser exceptions.

`io.fluxzero.diagnostics.configuration` logs successful initial loads at DEBUG in `TestFixture` and
INFO in ordinary applications. Changes and recovery use INFO. The default observer for direct files
uses `io.fluxzero.diagnostics.files`. The first failure logs a WARN marked `ignoreError`. After
`fluxzero.config.reloadErrorAfter` (`FLUXZERO_CONFIG_RELOAD_ERROR_AFTER`, default `PT10S`), a recheck
that still fails logs one unmarked ERROR per continuous failure per registration. Recovery resets
escalation. If the scheduler rejects the escalation timer, the ERROR is immediate. Set `PT0S` to disable
escalation. A working polling fallback alone does not escalate.
The configured logging provider determines which events reach Fluxzero and whether it honors the marker.

## Shared properties and module packaging

All classpath `application.properties` resources are merged. Put shared defaults in a common module and let executable
modules inherit them. Conflicting values for a key depend on class-loader order and cause a warning; intentional
overrides belong in a higher-priority source, such as environment/system properties or configured extra locations.

Always resolve feature configuration through `ApplicationProperties`, or the configured `PropertySource` at a builder
or configuration boundary. Do not add a feature-specific property helper or read environment/system/file values
directly. This preserves shared precedence, normalization, placeholders, decryption and test overrides.

Separate classpath resources and nested JARs retain module properties. A custom uber-JAR that collapses resources with
the same name must merge overlapping properties itself. Spring integration cannot recover a file discarded during
packaging. Verify the packaged application when its runtime configuration depends on defaults from multiple modules.

### Packed Model substeps

The SDK automatically advertises its supported packed Model membership versions during the WebSocket handshake.
A supporting Runtime can use lossless v8 for non-zero substeps; older peers retain the existing representation.
This is protocol capability negotiation, independent of application properties and `fluxzero.defaults.version`.

A supporting Runtime compacts full memberships only for capable receiving sessions. Old clients retain the lossless
fallback, and new clients continue to read old replies. No stored data changes or migration are involved. Updating
only the SDK cannot repair an old Runtime that omits substeps. Zero-only responses and Graph-embedded event pages
retain their existing representation. Request count and payload-byte limits retain their existing meaning; metadata
still contributes to total response size.

## Interceptor current-input checks

`fluxzero.interceptApply.assertCurrent` (`FLUXZERO_INTERCEPT_APPLY_ASSERT_CURRENT`) explicitly enables/disables
current-input legality checks. Without it, DEFAULT interceptors enable them from defaults version `2026.10.04`.
Absent/older defaults preserve replacement-only behavior. Explicit `AssertCurrent.ENABLED`/`DISABLED` wins.

Collection-value search uses threshold `2026.10.09` and override `fluxzero.search.collectionValues`
(`FLUXZERO_SEARCH_COLLECTION_VALUES`). The override wins in either direction. Prepare indexed collections on a compatible
Runtime before enabling it; see [search maintenance](../operations/search-maintenance.md).

Retention and storage of a single search collection use `fluxzero.search.retention.<collection>` and
`fluxzero.search.storage.<collection>`; see
[settings per collection](../operations/search-maintenance.md#settings-per-collection-in-application-properties).
