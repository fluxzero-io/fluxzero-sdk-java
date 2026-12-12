Use custom metrics for operational observations, diagnostics, and dashboards. Metrics are
`MessageType.METRICS` messages; they are not domain events and must never reconstruct or decide business state.

## Publish after successful domain changes

Publish a small immutable payload with `Fluxzero.publishMetrics(...)`. The call delegates to `MetricsGateway`; its
default overload uses `Guarantee.NONE`. Use `@HandleMetrics` for a metrics consumer. It is a specialization of
`@HandleMessage(MessageType.METRICS)`.

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import org.springframework.stereotype.Component;

record BuildTransitionMetric(
        String pipelineId, String buildId, String previousStatus, String newStatus) {
}

@Component
@Consumer(name = "build-transition-metrics")
final class BuildTransitionMetrics {
    @HandleEvent
    void on(BuildStarted event) {
        Fluxzero.publishMetrics(new BuildTransitionMetric(
                event.pipelineId(), event.buildId(), "QUEUED", "RUNNING"));
    }
}

@Component
@Consumer(name = "build-metrics-sink")
final class MetricsSink {
    @HandleMetrics
    void on(BuildTransitionMetric metric) {
        // Forward to operational monitoring only.
    }
}
```

`@Component` is the Spring discovery mechanism; `@Consumer` configures tracked consumption but does not itself create a Spring bean. Outside Spring, register both instances explicitly on the configured `Fluxzero` client. A fixture that receives handler instances proves test registration only, not production discovery.

For a metric that describes a successful Model transition, publish from an event handler for the already-applied
update. Do not publish from `@Apply`: apply methods must remain pure and run again during Model reconstruction.
Publishing from the command handler before `assertAndApply(...)` can also report a transition that later fails.

Keep sensitive or protected request values out of the metric. Prefer stable IDs, transition names, counts, and elapsed
durations. If another component must react to the observation to enforce business behavior, model that interaction as a
command or domain event instead.

## Assert the metrics channel directly

Parent-owned schedules emit `ScheduleAutoCancelled(scheduleId, messageId, deadline)` after actual removal from stored
scheduling. It contains no payload or raw parent IDs. Publication is best effort and does not prove that an already
delivered command was stopped; never use this metric as an exactly-once cleanup trigger.

`TestFixture` collects metrics separately from commands, events, errors, and results:

```java
fixture.whenCommand(startBuild)
        .<BuildTransitionMetric>expectMetric(metric ->
                metric.buildId().equals("build-7")
                && metric.previousStatus().equals("QUEUED")
                && metric.newStatus().equals("RUNNING"));

fixture.whenCommand(repeatedBuildStart)
        .expectExceptionalResult()
        .expectNoMetricsLike(BuildTransitionMetric.class);
```

Use `expectMetrics(...)` for inclusive payload/class matching, `expectMetric(...)` for one predicate,
`expectOnlyMetrics(...)` when every metric is part of the contract, and `expectNoMetricsLike(...)` or
`expectNoMetricLike(...)` for a targeted negative assertion. `expectNoMetrics()` also rejects SDK tracking metrics, so
it is usually too broad for an asynchronous fixture.

## Separate fixture seeding from production replay

Given-phase effects are fully processed but are not collected by the next Then phase. In particular,
`givenModelEvents(...)` applies and commits its supplied updates; event observers registered at that time can run and
publish hidden setup metrics. If the test is meant to prove that passive production Model loading emits no custom
metric, seed serialized history first, register the metrics observer afterward, then load or query the Model in
When.

Do not describe `givenModelEvents(...)` itself as passive event-store replay. A literal production-replay test stores
serialized historical events, starts the production observers, loads the Model in When, and asserts that loading
does not publish the custom metric.

## Monitoring metrics consumers

Metrics consumers do not emit per-message processing metrics by default, to avoid a feedback loop. Applications can
opt into local aggregation of the existing `ProcessBatchEvent`, `HandleMessageEvent`, and `CompleteMessageEvent`
observations for `MessageType.METRICS`:

```properties
fluxzero.metrics.consumerMonitoring.enabled=true
fluxzero.metrics.consumerMonitoring.interval=PT1M
fluxzero.metrics.consumerMonitoring.logToStdout=true
```

The interval defaults to one minute and accepts ISO-8601 durations of at least one second. Standard-output logging is
optional and defaults to `false`. These settings use the application's existing property source. Calling
`disableTrackingMetrics()` takes precedence over the opt-in.

An `AggregatingMetricsGateway` collects these observations in memory and periodically publishes a
`ConsumerMetricsSummary` through the normal metrics gateway. Processing a summary only updates the local counters;
it cannot immediately publish another summary. Custom metrics and processing metrics for other message types retain
their existing publication behavior. No Runtime upgrade or new protocol operation is required.

Each summary contains cumulative counts, total and maximum durations, and observation timestamps, grouped by consumer,
topic, and namespace. Compute rates from differences between successive snapshots with the same `startedAt` value.
Handler invocations and asynchronous completions are separate populations. Batch message counts describe observed
batches, not successful handler executions or committed checkpoints. This adds no new instrumentation: a batch that
has not returned, an idle read, or time spent inside an external OpenSearch client is not measured separately.

Publication runs off the consumer and timer threads, with at most one round outstanding. If delivery stalls, later
network rounds are skipped while counters continue accumulating; optional JSON lines on standard output still expose
the latest snapshots. Summaries are best effort (`Guarantee.SENT`), so cumulative totals also tolerate missing rounds.
Explicitly published metrics with stronger guarantees retain their normal gateway behavior.

The collector retains at most 256 consumer/topic/namespace groups per application, without payloads, handler names,
tracker IDs, or arbitrary metadata. Observations for additional groups are discarded and reported by the
application-wide `droppedObservations` counter in each summary. Counters reset on application restart. Shutdown cancels
the timer and publication worker; it does not flush a final summary.
