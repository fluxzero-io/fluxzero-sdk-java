# Read and test application properties

Use `io.fluxzero.sdk.configuration.ApplicationProperties` in the handler that needs a deployment value. This
keeps the application's source precedence, placeholders, decryption and fixture overrides together. Do not add a
settings bean or a property utility per feature.

```java
String endpoint = ApplicationProperties.requireProperty("partner.receipt-url");
String caption = ApplicationProperties.getProperty("shop.caption", "My shop");
int maxItems = ApplicationProperties.getIntegerProperty("shop.max-items", 50);
```

`partner.receipt-url` can be supplied as `PARTNER_RECEIPT_URL`. The order of sources is in
`/docs/sdk/configuration`; SDK-owned names are in `/docs/sdk/configuration/property-names`.

## Validate where the value is used

`requireProperty` rejects an absent property, not an empty string. A default is also used only when a property is
absent. Reject blank text where it is invalid and parse durations, numbers or URLs before performing the operation.
A complete request URL and a base URL to which paths are appended have different contracts: the latter must not
contain a query or fragment. Keep that validation at the integration boundary that owns the URL.

<a id="inject-typed-settings"></a>

Read configuration from the active application in the local integration command or query; see
`/docs/sdk/manuals/web-requests`. Do not cache it in a process-global static field, which can mix applications and
bypass fixture overrides. A builder/configuration component must read its explicitly configured `PropertySource`
instead of another active application's source. Validate required configuration during bootstrap when the
application must refuse to start with invalid settings.

Do not read properties from `@Apply`. Model reconstruction must use the recorded input, not today's configuration.
If configuration determines a domain value, resolve that value before sending the command and record it in the
payload. Credentials stay in the integration boundary; they do not belong in domain payloads.

## Override the property in a behavior test

Supply the property on the fixture and invoke the real local integration command with JSON. Register an HTTP
stub at the configured URL and assert the resulting request and response. This proves that the operation uses the
property; a direct test of a settings constructor would not prove that connection.

```java
TestFixture.create(new PartnerStub())
        .withProperty("partner.receipt-url", "https://partner.test/receipts")
        .whenCommand("/receipts/send.json")
        .expectWebRequest(request -> request.getUrl().equals("https://partner.test/receipts"));
```

`PartnerStub` follows `/docs/sdk/testing/http-stubs`. Give independent tests for missing, blank and malformed
required values. Keep all other inputs valid so each test proves its intended rejection.

`withProperty(name, value)` is fixture-scoped and wins over ordinary sources. Values are converted with
`toString()`. Passing `null` removes the override; it may reveal a lower-priority source and does not force the
property to be absent.

## Shared module defaults

All classpath `application.properties` resources are merged. Shared defaults can live in a common module.
Conflicting keys depend on class-loader order and cause a warning; intentional overrides belong in a higher
priority source. A custom uber-JAR must merge overlapping property resources itself. Spring cannot recover a
resource discarded during packaging. Verify the packaged application's configuration when it depends on several
modules' defaults.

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

Feature-specific semantics stay with the feature: `/docs/sdk/entities/intercept-apply` describes current-input
checks, and `/docs/sdk/operations/search-maintenance` describes collection-value indexes and their override.
