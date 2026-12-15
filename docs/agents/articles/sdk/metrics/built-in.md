Fluxzero publishes SDK and runtime activity as `MessageType.METRICS` messages. Consume these signals with
`@HandleMetrics` for diagnostics, dashboards, alerting, and application operations. They are not domain events and
must not reconstruct state, authorize behavior, or decide a business transition.

Metrics are intentionally high-volume and generally have shorter, platform-configurable retention than business
messages. Do not assume a fixed retention period. Export or aggregate signals that must survive beyond the configured
metrics log.

## Handler and tracker signals

The most useful SDK payloads for application operations are:

| Payload | Important fields and interpretation |
| --- | --- |
| `HandleMessageEvent` | `consumer`, `handler`, `messageIndex`, `messageType`, `topic`, `payloadType`, `exceptionalResult`, `nanosecondDuration`, and `completed`. A false `completed` means an asynchronous result is pending. |
| `CompleteMessageEvent` | The final success/failure and total duration of an asynchronous handler result. Correlate by consumer, handler, index, type, topic, and payload type. |
| `ProcessBatchEvent` | `consumer`, `trackerId`, message type/topic, segment, last index, batch size, and duration. Use successive observations to diagnose throughput and stalled consumers. |
| `IgnoreMessageEvent` | A matching handler was deliberately not invoked. `reason=expiredRequest` means its effective request timeout elapsed before invocation; this is not a handler failure. |
| `PauseTrackerEvent` | Identifies a consumer and tracker that paused while idle or backing off. A pause alone is not failure evidence. |

`HandlerMonitor` and `TrackerMonitor` publish the standard handler and tracker signals. An initial
`HandleMessageEvent(completed=false)` leaves the outcome pending until a matching `CompleteMessageEvent` arrives.
Before closing the client, the SDK stops automatic metrics for cache evictions, handler execution,
skipped messages, batches, tracker pauses and scheduled host measurements.
A handler that finishes later can leave the initial signal without a matching completion.

Expired-request behavior is handler-specific. Commands preserve execution by default after a sender-side timeout,
while queries and ordinary HTTP request handlers normally skip an indexed request that expired before invocation.
Local requests without a log index are not skipped by this mechanism. During deliberate historical replay, set
`skipExpiredRequests = false` only when those old requests really should run.

## Runtime operation inventory

Operation payloads show runtime requests, results, or maintenance activity. A request-shaped metric is not by itself
proof that the operation succeeded; correlate it with its result, an error signal, or direct after-state verification.

### Dispatch and tracking

| Payload | Meaning |
| --- | --- |
| `Append.Metric` | A batch was appended to a message log. |
| `SetRetentionTime` | A log-retention update was requested. |
| `Read` / `ReadResult.Metric` | A tracker requested and received a batch from its position. |
| `ReadFromIndex` / `ReadFromIndexResult.Metric` | A bounded diagnostic or reprocessing read started at an explicit index. |
| `GetPosition` / `GetPositionResult` | A durable consumer position was requested and returned. |
| `StorePosition` | A segment position update was submitted. `topic` identifies the tracked custom topic or document collection; absent/null means an unscoped stream or an older producer. |
| `ResetPosition` | All segment positions for a consumer were forcibly reset. |
| `DisconnectTracker` | A named tracker was disconnected from its consumer. |

### Events and relationships

| Payload | Meaning |
| --- | --- |
| `GetRelationships` / `GetRelationshipsResult` | Relationship records were requested and returned. |

### Independent Models and Graphs

The request types below emit their nested `Metric` payloads, not the whole Model/event content. These types live
under `io.fluxzero.common.api.modeling`; use them for diagnostics, not as application write commands.

| Payload | Meaning |
| --- | --- |
| `CommitModels.Metric` / `CommitModelsResult.Metric` | Atomic Model commit request and its result/conflicts |
| `GetModelEvents.Metric` / `GetModelEventsResult.Metric` | Model-history request and returned event-page statistics |
| `GetModelGraph.Metric` / `GetModelGraphResult.Metric` | Graph request and returned graph/event statistics |
| `PlanModelDeletion.Metric` / `ModelDeletionPlan.Metric` | Physical erasure planning and the resulting scope |
| `DeleteModel.Metric` / `ModelDeletionResult.Metric` | Erasure request and result, including affected Model scope |

A Graph read inside Model `@Apply` can emit an automatic WebSocket request metric. During replay, correlate it
with the request that caused reconstruction. Application code in `@Apply` may not publish metrics itself.

Do not infer successful commit or completed erasure from the request metric alone. Inspect the result and qualify
the application-facing completion boundary.

### Scheduling

| Payload | Meaning |
| --- | --- |
| `Schedule.Metric` | One or more messages were scheduled. |
| `CancelSchedule` | A scheduled message was cancelled. |
| `GetSchedule` / `GetScheduleResult.Metric` | Schedule state was requested and returned. |

### Documents and search

| Payload | Meaning |
| --- | --- |
| `IndexDocuments.Metric` | Documents were submitted for indexing. |
| `SearchDocuments` / `SearchDocumentsResult.Metric` | A search request and its result. |
| `GetDocument` / `GetDocumentResult.Metric` | One document was requested and returned. |
| `GetDocuments` / `GetDocumentsResult.Metric` | Multiple documents were requested and returned. |
| `HasDocument` | Document existence was checked. |
| `DeleteDocumentById` | One document was deleted by collection and ID. |
| `DeleteDocuments` | All documents matching a search query were deleted. |
| `DeleteCollection` | An entire document collection was deleted. |
| `MoveDocumentById` | One document was moved to another collection. |
| `MoveDocuments` | Matching documents were moved to another collection. |
| `BulkUpdateDocuments.Metric` | Ordered index/delete updates were applied in bulk. |
| `GetFacetStats` / `GetFacetStatsResult.Metric` | Facet value counts were requested and returned. |

Search request metrics preserve their payload types and request IDs, but reduce `lastHit` to `{"id":"..."}`.
This also applies to response `metadata.request` and nested collection-search requests. Other cursor properties
are absent from metrics. Transport requests retain their full last-hit document; metrics cannot resume searches.

### Results, connections, host, and cache

`VoidResult`, `BooleanResult`, and `StringResult` are ordinary runtime acknowledgements or values. `ErrorResult`
indicates a failed runtime request. `ConnectEvent` and `DisconnectEvent` report WebSocket session lifecycle.

When enabled, host collection publishes `HostMetrics` containing the available CPU, container, disk, file-descriptor,
JVM class, garbage collection, memory, thread, and uptime measurements; collectors do not publish separate messages.
`CacheEvictionEvent` can expose SDK cache pressure. Treat these as application-process health signals; managed database and cluster internals remain a
platform concern.

## Consume selectively

Register narrow handlers for the payloads an operational component needs:

```java
@Component
@Consumer(name = "handler-health-metrics")
final class HandlerHealthMetrics {
    @HandleMetrics
    void on(HandleMessageEvent metric) {
        if (metric.isCompleted() && metric.isExceptionalResult()) {
            // Forward a small operational signal; do not trigger business state changes.
        }
    }

    @HandleMetrics
    void on(IgnoreMessageEvent metric) {
        if (IgnoreMessageEvent.EXPIRED_REQUEST.equals(metric.getReason())) {
            // Count or alert on unexpected expiry by handler and payload type.
        }
    }
}
```

Keep protected payload values out of exported labels and logs. Prefer stable identifiers, type names, counts, and
durations. `FluxzeroBuilder.disableTrackingMetrics()` disables standard tracking metrics globally; `DisableMetrics`
can suppress them more narrowly. Suppress only intentionally measured noise, not evidence of an unresolved failure.
