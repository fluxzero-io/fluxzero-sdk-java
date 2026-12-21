# Rebuild a current view while new changes continue

Use this to reconstruct a searchable view from retained Model history without pausing its live updates. Start
with the current-state writer in `/docs/sdk/search/current-projections`: one EVENT consumer owns the row, and
refresh messages carry IDs. The writer loads current source state and deletes the row when its source is gone.

This procedure requires retained history for the selected range. It cannot restore erased Models or reconstruct
facts that the application no longer retains.

## 1. Keep the existing writer

Keep `ProjectUpdates` and `ProjectOverview` running with their existing consumer names. The writer must handle
repeated and delayed `RefreshProject` messages, including one for a deleted project. Do not run a second writer
that stores historical snapshots beside it: a stable document ID prevents duplicate rows, but an older write
can still replace a newer value or resurrect a deleted row.

## 2. Send refresh signals from a bounded replay

```java
@Component
@Consumer(name = "project-overview-rebuild-20270115", minIndex = 0,
          maxIndexExclusive = ProjectOverviewRebuild.UNTIL,
          errorHandler = ForeverRetryingErrorHandler.class)
public class ProjectOverviewRebuild {
    // 2027-01-15T08:00:00Z, chosen before this repair starts.
    public static final long UNTIL = 1_800_000_000_000L << 16;

    @HandleEvent
    void refresh(Graph<Project> graph) {
        Project source = graph.get();
        if (source == null && graph.previous() != null) {
            source = graph.previous().get();
        }
        if (source != null) {
            Fluxzero.publishEvent(new RefreshProject(source.projectId()));
        }
    }
}
```

The temporary consumer reads old Project changes and publishes IDs into the existing writer's stream. Its
historic Graph is used only to identify the project. The writer reads current state, so processing an old change
after a new one converges to the current row. A deletion identifies its project through the previous Graph.

Choose a new consumer name and a fixed exclusive end before the rebuild starts. The value is milliseconds since
1970 shifted 16 bits; `IndexUtils.indexFromTimestamp(instant)` computes it. Keep the normal live observers active
throughout. Do not reset their positions or add the rebuild annotation to the row-writing class.

The signal consumer must not skip failed publications. The example uses
`ForeverRetryingErrorHandler` for the same retry boundary as the live signal consumer. Retrying these ID-only refreshes is safe; monitor lag and fix permanent failures.

## 3. Reconcile and remove the temporary consumer

After the bounded consumer has finished, let the writer drain its refreshes. Compare source IDs and stored row
IDs, including rows whose source has been deleted. If retained history does not cover that cohort, enumerate
those IDs under an explicit bounded reconciliation procedure and send them through the same writer. A scan of
only existing source Models cannot remove orphan rows. Do not call an offset-paged scan of changing data a fixed
snapshot.

Check the application's query results, then remove `ProjectOverviewRebuild`. Reaching the replay end alone is
not evidence that every row is correct or that all writer effects have completed.

## Test it

In an asynchronous fixture, build current source state with JSON commands, then send a delayed refresh and
assert the latest row through a query. Delete a source, send the refresh again and assert that the row stays
absent. Move a child and assert both affected rows. Test rebuilding a missing row and removing an orphan row.
These tests establish convergence; qualify a real historical replay separately against retained logs and the
chosen consumer bounds.

## See also

- `/docs/sdk/search/current-projections`: the single writer and current read boundary.
- `/docs/sdk/manuals/consumers`: ordinary replay from a new consumer name.
- `/docs/sdk/guides/migrate-document-collection`: rewriting stored documents in a new shape.
