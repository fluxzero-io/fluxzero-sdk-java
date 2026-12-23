# Tracker context, cancellation and shutdown

Use `Tracker.current()` for the original fetched batch during processing, including batch interceptor cleanup.
Between batches, a flow regulator or tracking client sees the tracker identity with a null `messageBatch`.
A snapshot captured during processing keeps its own batch reference for as long as that snapshot is held.

Canceling a tracking registration stops fetching new batches and waits at most one second for its tracker threads,
sharing that budget across parallel trackers. Active batches are not interrupted. Closing the Fluxzero instance
instead gives all consumers together the budget of `fluxzero.shutdown.trackingTimeoutMillis` (default 10000). When handler tracking is stopped,
in-flight callbacks retain their handlers; partial unregistration from a running consumer retains its existing behavior.
If cancellation returns with handler processing unfinished, its entire uncertain batch remains eligible for replay,
even if a later error-handler retry returns normally. Already executed effects may therefore repeat. A checkpoint
already started after completed processing may still finish. Direct DefaultTracker/proxy callbacks retain their own
completion policy, and `awaitAsyncResults=false` still permits acknowledgement before returned futures complete.
Interceptor cleanup follows worker exit. Custom cleanup must itself be bounded; this is not a global shutdown deadline.

An active batch requests release of its segment ownership after finishing
with a `DisconnectTracker` using `STORED` delivery. This also applies when other consumers keep the client connected. Cancellation from
inside a handler releases ownership only after the processing stack has returned. A Runtime handover is not an
exactly-once guarantee after a crash; retain the usual replay-safe handling of external side effects.

Closing the client gives outstanding terminal releases a bounded grace period before closing the transport.
The caching wrapper and WebSocket tracking client each wait at most two seconds; an already completed release
adds no wait. Admitted result callbacks receive at most one additional second. Other WebSocket clients allow
one second for already-issued commands, without waiting for long polls. These are per-component budgets and
can accumulate during full application shutdown. A disconnected Runtime or a timeout still requires the usual
replay-safe recovery; closing from a result callback does not wait on that callback itself.
