Handlers receive Fluxzero messages. Keep them focused on orchestration and leave domain transitions in payload methods.

Common handlers:

- `@HandleCommand` changes state or invokes command behavior.
- `@HandleQuery` returns read-only data.
- `@HandleEvent` reacts asynchronously to facts.
- `@HandleDocument` maintains read models in stateful handlers.
- `@HandleSchedule` handles scheduled follow-up work.

Prefer self-handling commands and queries for reusable operations, including external API interactions. Put the
`WebRequestGateway` call in the local payload handler; callers dispatch the command/query instead of injecting an
API-service bean. Read `/docs/sdk/web/outbound-requests` for Java/Kotlin examples and endpoint-stub tests. Standalone
components remain useful for event consumers, grouped orchestration or existing dependencies that require injection;
an external API call alone does not require one.

Handler placement defaults:

- Use standalone Spring `@Component` handlers with `@Consumer` when a handler needs an isolated tracking group, retry stream, or segment processing.
- For command/query payloads that carry their own behavior, omit `@TrackSelf` for immediate local self-handling. Add `@TrackSelf` only when the payload must be published and processed through tracked delivery; read self-handling query placement before choosing because persistence, replay, timeout, and consumer behavior change.
- Use `@Stateful` for long-lived projections and sagas that maintain searchable state.
- Use `@LocalHandler` on standalone/component handlers for synchronous local reads or helpers that should bypass persisted tracking by default. An ordinary self-handling request without `@TrackSelf` is already local, also when its class is registered as a handler: it then ignores such payloads from other applications unless it has `@LocalHandler(allowExternalMessages = true)`. Schedules of local handlers stay in memory in the scheduling application; with `logMessage = true` each handled schedule is also published to the schedule log as a record. Such a schedule belongs to one instance: other instances cannot read or cancel it, it ends with the instance, and a periodic one runs in every instance. Use a tracked handler or `@TrackSelf` for schedules that must survive a restart or run once per application.

Local command/query dispatch does not change the nested HTTP transport. A local integration self-handler still gets
the gateway's normal HTTP audit and configured transport retries. It needs neither `@Consumer` nor `@TrackSelf`
unless the operation itself requires a tracked delivery boundary. An existing post-commit consumer can call it and
retain responsibility for handling the outcome.

## Make standalone production handlers discoverable

In Spring, put `@Component` on an ordinary standalone handler. Add `@Consumer` when the handler needs a stable named tracking position or non-default tracking configuration:

```java
@Component
@Consumer(name = "release-note-projection")
final class ReleaseNoteProjection {
    @HandleEvent
    void on(ReleaseNoteChanged event) {
        // Maintain the projection.
    }
}
```

`@Consumer` configures message tracking; it is not a Spring stereotype and does not make the class discoverable. Outside Spring, register the instance on the configured client:

```java
configuredFluxzero.registerHandlers(new ReleaseNoteProjection());
```

`@Stateful` types and scanned `@TrackSelf` payloads have dedicated discovery paths; do not generalize those paths to an ordinary standalone handler. `TestFixture.create(handler)` and `fixture.registerHandlers(handler)` are fixture-only registration. They can make a test green even when the production class is neither a Spring bean nor explicitly registered, so every production-oriented snippet must show one production discovery mechanism.

Handler parameter resolution can inject the payload, `Sender`/user context, metadata, current time, entity state, schedules, web request/response/session objects, Spring beans, and other supported runtime context. Prefer these injected parameters over static lookups.

## Inject an existing Spring bean explicitly

In a Spring-configured Fluxzero application, annotate a bean parameter with
`org.springframework.beans.factory.annotation.Autowired`; a bare service-typed parameter is not enough:

```java
@Component
final class CatalogueHandler {
    @HandleCommand
    void handle(RefreshCatalogue command, @Autowired CatalogueService service) {
        service.refresh(command);
    }
}
```

```kotlin
@Component
class CatalogueHandler {
    @HandleCommand
    fun handle(command: RefreshCatalogue, @Autowired service: CatalogueService) {
        service.refresh(command)
    }
}
```

When multiple beans match, add `@Qualifier("beanName")` to the parameter or mark the intended bean `@Primary`.
Missing or ambiguous resolution prevents injection and is diagnosed; test the production Spring context, not only
`fixture.withBean(...)`. Use this for existing application dependencies, not as a replacement for Model injection
or the self-handling outbound-request pattern. Constructor injection remains available for ordinary Spring beans.

## Tracking and fixture registration

Use `@Consumer` for explicit tracking shape: name, thread count, fetch size, segments, single-tracker behavior, passive consumers, index bounds, namespaces, and interceptors. Keep defaults until a real reliability or throughput need appears, then read tracking and runtime interaction before changing replay or cross-app delivery behavior.

In tests, register class-based handlers explicitly when behavior depends on separately discovered classes such as `@Stateful` or `@SocketEndpoint`. Do not register ordinary local self-handling payload classes merely to dispatch them. A synchronous fixture handles a dispatched self-handler locally, while an asynchronous fixture can discover and register dispatched `@TrackSelf` payloads; register a track-self class explicitly only when the scenario cannot dispatch an instance first.

If multiple consumers handle the same command, each eligible handler may process it. For request commands, the first produced result completes the request, so avoid multiple result-producing command handlers unless that is deliberate.

Consumer positions advance per consumer and segment. Replay or position-management requests are platform operations; do not simulate them in application handler code. Application handlers must still be replay-safe because managed recovery can redeliver messages.

Read sagas before adding `@Stateful` workflow state, and read scheduling before using `@HandleSchedule`, `@Periodic`, or `CancelPeriodic`.

Read error corrections before adding `@HandleError` or retrying a failed trigger. The focused article separates the reported error from its `@Trigger`, compares retry/compensation/correction, and tests both the failure and observable recovery.
