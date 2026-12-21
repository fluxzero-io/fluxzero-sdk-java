Use `TestFixture` for local behavior tests. Register external handler components and annotation-driven class handlers that participate in the scenario. Do not register every ordinary local self-handling command/query payload class: dispatching its payload lets the local registry discover its own handler, while explicit registration of a zero-component class with a zero-parameter method can make that method match unrelated messages.

During an active Fluxzero dev session, write and change these tests normally but let the dev server execute them. It
selects changed or impacted tests and reports the exact decision through `get_test_status`; do not start a parallel
wrapper test run. Selective execution changes how quickly evidence is produced, not what evidence the test must prove.

Before declaring the implementation complete, map every material requirement to one direct observation that would fail
if that requirement were removed. Use the verification-boundaries inventory for independent validation, transition,
rejected-effect cleanup, replay, generated-contract, and restart proof; use scenario phases for the exact fixture shape.

Typical checks:

- Command tests dispatch the command and assert emitted events, errors, follow-up messages, or state observed after a later load/query.
- Query tests assert typed results.
- Web endpoint tests call `whenGet`, `whenPost`, their `...ByUser` variants, or `whenWebRequestByUser`.
- Integration side effects can be asserted with `expectWebRequest`.

`TestFixture.create(...)` runs synchronously in the same thread and is the default for focused behavior tests. Use `TestFixture.createAsync(...)` when testing asynchronous consumers, tracking behavior, and `@HandleError`. Given steps are processed and at rest before the When step runs; later Then assertions focus on the When step, not every setup message. For multi-step helpers, exact message counts, result extraction, and active-versus-new schedules, read scenario phases.

Both fixture modes register the consumer selection of newly discovered `@TrackSelf` payloads and automatic Model commands before dispatch proceeds. Async fixtures also start their trackers. A failed registration remains a failure for that type; use a fresh fixture after correcting its configuration, rather than retrying a partially installed handler.

Synchronous fixtures apply the same per-consumer payload/route selection as tracking, including handler unions,
serializer aliases and upcaster inputs. Ordinary expectations therefore catch filters that exclude a required
message. Logical inputs use `Serializer.describeSerialization` without body evaluation; unknown descriptions,
custom envelopes and generic containers stay broad. Supplied legacy `SerializedMessage` inputs retain their original type and revision for selection. Genuine
local handlers bypass the check. The shared `fluxzero.tracking.consumerFiltering=false` property
(`FLUXZERO_TRACKING_CONSUMER_FILTERING`) or a per-consumer `consumerFiltering(false)` override disables it.
Synchronous fixtures also apply the `handlerInterceptors` and `dispatchInterceptors` of a tracked handler's
`@Consumer` around each invocation, as a tracker does. Like a tracker, a tracked handler does not inherit the
dispatch interceptors of the handler that published its input; local handlers run as part of their caller and get no
consumer interceptors of their own. `batchInterceptors` do not run, because there are no batches; a handler assigned to
several consumers runs once without consumer interceptors.
Both fixtures deliver a locally handled message to tracked handlers only when production would publish it: when no
local handler handles it, or when a matching `@LocalHandler(logMessage = true)` logs it (once). Every matching local
event handler gets the event; passive tracked handlers do not see a locally handled request.
The fixture retains synchronous execution: custom `DispatchInterceptor.modifySerializedMessage` transformations,
batching, batch interceptors, retries and delivery timing require async coverage; transport negotiation needs a
connected server test.

Use the fixture APIs rather than mocking internals:

- `givenCommands`, `givenEvents`, `givenDocuments`, `givenStateful`, and schedule setup for preconditions.
- `givenModelEvents` for synthetic Model reconstruction from supplied historical events, after `registerCasters`.
  It uses current code and writes fresh fixture state; see reconstruction and Model migration testing for retained old storage.
- `whenCommand`, `whenQuery`, `whenSearching`, `whenGet`/`whenPost`, time movement, and upcasting for behavior under test.
- Then assertions for events, documents, command/query results, exceptions, search results, web responses, metrics, schedules, and outgoing web requests.

Do not directly call `@Apply`, `@AssertLegal`, or handler methods as the main proof of domain behavior. Such calls bypass dispatch metadata, validation, authorization, event storage, and replay. A narrow unit test may supplement a fixture scenario, but each product rule must be proven through its real Fluxzero command/query boundary.

Use JSON resources for commands, events and expected payloads, with serialization metadata such as `@class`
and `@extends`. A small query may use its constructor; use JSON for larger queries too. Keep resources next to the
domain test package. The same convention applies to current behavior and historical payloads.

For registered types, `@class` may be a unique simple name or distinguishing suffix; otherwise use an FQN. Use
`@revision` for historical serialized roots, and type aliases for compatible historical class/package renames.
Arrays and NDJSON resources can mix current and revisioned records. Read the focused JSON-fixture and revisioned-JSON
articles before constructing migration fixtures.

User-aware fixtures require a working application `UserProvider`, including when `...ByUser` receives a constructed
`User`. Keep the CLI starter's provider and its
`META-INF/services/io.fluxzero.sdk.tracking.handling.authentication.UserProvider` registration, or register the provider
explicitly on the fixture builder with `DefaultFluxzero.builder().registerUserProvider(new SenderProvider())`.
A plain `TestFixture.create(...)` does not start Spring or discover arbitrary Spring beans. Without a registered provider,
the SDK's no-op fallback does not preserve the supplied user in metadata; the fixture wrapper does not supply that
missing implementation. Deferring browser login does not remove the domain's need for user identity.

The default fixture wrapper falls back to the configured provider's system user when no active user is present and delegates ID lookup to that provider. Use `whenCommandByUser`, `whenQueryByUser`, and related helpers for user-sensitive rules. To exercise a configured provider's `getUserById(...)`, keep the normal fixture wrapper and pass a user ID, not a constructed `User`, in at least one scenario. Use `withProductionUserProvider()` separately for unauthenticated/no-fallback behavior; it switches to the process-wide `UserProvider.defaultUserProvider` and does not preserve an arbitrary provider registered only on that fixture builder.

Passing a constructed `User` skips only the fixture's initial ID lookup. Metadata creation still uses the configured
provider. With `AbstractUserProvider` and ID metadata enabled (`fluxzero.defaults.version >= 2026.08.04` or the explicit
`fluxzero.auth.useUserIdMetadata` property), later message resolution can call `getUserById(...)`; configure it to resolve
the supplied identity. A refreshing provider can also replace roles from current application state. Do not disable the
new defaults or pass an actor in the business payload to conceal an absent provider.

Neither a constructed user nor a user ID proves HTTP credential establishment: `...ByUser` helpers add or resolve `$user` directly. When a frontend signs in with a cookie or bearer token, use HTTP authentication boundary testing and at least one raw `whenWebRequest(...)` carrying that credential.

For ownership rules, dispatch as a named user, observe the state in a later step so Model reconstruction is exercised, then try the follow-up command as both the owner and another user. Fix time-dependent scenarios with `atFixedTime(...)` or fixture time movement; never make a test depend on the machine's current date.

When a product brief asks for a frontend-callable API, use a two-layer test matrix:

| Layer | What to prove |
| --- | --- |
| Command/query | Domain success, illegal transitions, duplicates, validation, authorization, search/count results, and side effects |
| HTTP/WebSocket | Every advertised operation is reachable with the expected request/response fields, caller identity, status/error mapping, and live delivery |

At minimum, add one transport test per frontend-callable operation plus negative transport tests for product-critical constraints. Directly invoking an endpoint method can be useful as a narrow unit test, but it does not prove route binding, payload mapping, user propagation, or response conversion. Use the focused routed HTTP endpoint testing article to build an operation matrix and keep domain, routed HTTP, and served OpenAPI evidence separate.

Turn the product brief and implemented domain errors into a coverage checklist. Cover every required success path and every implemented error branch for those requirements, including close-before-open style transitions. Exercise bulk/import commands as bulk operations, including successful multi-item execution, duplicate-in-request and existing-state collisions, authorization, and the selected failure/visibility semantics; testing only the child command is insufficient. Use the focused bulk-workflow matrix to distinguish local nested rollback, external partial commit, fail-fast behavior, continue-and-report best effort, and staged all-or-nothing behavior.

For independent validation, roles, query fields, and state branches, use the behavior-matrix article. Keep all control inputs valid, change one cause per negative scenario, assert the intended exception type/path or domain rule, and prove both exact-role and inherited-role outcomes. A single payload that violates two constraints cannot protect either constraint independently.
For a lifecycle, enumerate each command against `MISSING` and every source state, including repeated and conflicting
terminal outcomes. When a product requires the same transition from two source states, test both. Pair successful
event/metric assertions with rejected-command assertions for no event, no custom metric, and unchanged state.

For WebSocket endpoints, register `@SocketEndpoint` classes by class and model socket frames as websocket `WebRequest` messages with a stable `sessionId`. A live view needs two fixture scenarios: opening after seeded state must assert the initial snapshot payload, and an already-open session must receive a `WebResponse` after the domain command/event. When the product says all open viewers receive updates, open two distinct session IDs as Given state and assert one outgoing response for each ID. Querying a projection after the command proves state, not socket delivery. These are fixture-level socket behavior tests; use a local runtime client only when a real network handshake or serialization smoke test is required.

For generated OpenAPI or other discoverable contracts, request the served document through `TestFixture.whenGet(...)`, parse it, and assert paths, methods, operation IDs, request fields, and response schemas structurally. Reflection over `@ApiDoc` does not prove annotation processing or runtime route registration. Broad substring checks can pass when an operation is missing or bound to the wrong shape. Generated OpenAPI intentionally omits WebSocket lifecycle pseudo-methods; document that protocol separately and prove the socket route and delivery with WebSocket fixture scenarios.

For schema evolution, read serialization. Increment `@Revision` on changed top-level payloads/documents and verify
upcasters with `TestFixture.create().registerCasters(...).whenUpcasting(...)`. Preserve existing values when moving fields.
For cleanup, `expectOnlyScheduledCommands` checks When-phase dispatch attempts, not the whole active set; use
`expectOnlyActiveScheduledCommands` for active command payloads and `expectNoSchedules` for absence of both schedule kinds.
The asynchronous local fixture waits only for accepted schedule work: a rejected old parent lifetime or ignored
`ifAbsent` attempt neither replaces accepted pending work nor creates an additional consumer wait.
Running schedule batches remain pending even after cancellation or rescheduling; future attempts wait for the
fixture clock to advance. Returned asynchronous results follow the consumer's `awaitAsyncResults` setting.

For tracked handler failures that require compensation or a correction, use an asynchronous fixture and the error-corrections article. Assert the original `expectError(...)`, the triggered follow-up message, and its final observable result separately.

Prefer behavior assertions over direct state inspection. Do not add Mockito for core Fluxzero behavior; the fixture provides the runtime wiring.

When behavior depends on aliases, associations, or deadlines reconstructed from durable artifacts, use the focused
reconstruction article and name the tested boundary precisely. A new default fixture seeded with recorded artifacts is
synthetic reconstruction; persistence-backed restart requires a retained external runtime/client and a fresh application
without manual reseeding. For two independently correlated components, use the correlated-workflow matrix and the
behavior matrix so both directions, every message/reference pairing, late decisions, repeated compensation suppression,
interleaved workflows, and reconstructed routes are falsifiable.

Automatic JUnit fixture cleanup waits until owned resources are closed. It skips the response grace period for
requests that the completed test left unanswered, including expected timeout scenarios. Explicit application
`close()` calls retain their normal graceful response wait. To test a different cleanup grace period, configure
`fluxzero.shutdown.requestTimeoutMillis` (`FLUXZERO_SHUTDOWN_REQUEST_TIMEOUT_MILLIS`) in the fixture's application
property source; an explicit value takes precedence. This setting does not change request deadlines or wire metadata.
