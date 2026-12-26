# Independent Model Relationships

## Relationships

Use `@Parent` on the child:

```java
@Model
public record Task(
        @EntityId TaskId taskId,
        @Parent(pathInParent = "tasks") ProjectId projectId,
        TaskDetails details,
        boolean completed) {
}
```

The child remains an independent Model because its lifecycle is independent; `@Parent` expresses graph placement and
default cascade ownership. Being displayed below or deleted with the parent does not make it a `@Member`.

- Updating `projectId` moves the task.
- The parent and siblings do not need to load for a task-only change.
- Typed `Id<Parent>` supplies the relation type. A role is only needed for untyped/ambiguous IDs.
- An identified event-sourced `@Model` interface or abstract class can be the declared parent contract. Reads resolve
  its compatible concrete stored type at the same read boundary before choosing persistence, snapshots and replay
  handlers. Cascading assertion selection still uses the declared parent contract, including interface-only
  assertions; concrete-only assertions do not expand that scope. Unknown or incompatible stored types fail.
- For one polymorphic typed relation, use `@Parent(types = {Project.class, Folder.class}, ...) Id<?> parentId`; the
  concrete typed ID selects one statically declared parent type. Use separate properties for distinct relation roles.
- `@Parent(propagateSearch = false)` excludes that edge and its subtree from ancestor search Graphs and document
  notifications. It preserves ordinary Graph navigation, event handling, response placement and deletion ownership;
  the child's own `@Model(searchable = ...)` choice remains independent. Existing persisted edges need an explicit
  policy migration; changing an annotation alone does not rewrite them.
- `pathInParent` is a stable public graph-placement and serialization contract. A pathless relation remains available through
  typed `Graph` traversal and parent-deletion lifecycle handling, but is not emitted as a named JSON graph edge.
- A child is logically deleted by default when any parent referenced by that `@Parent` is finally deleted. Set
  `deleteOnParentDeletion = false` for deliberately detached or independently retained children.
- Use `required`, `maxChildren`, and `preventParentDeletion` for the common existing-parent, cardinality, and
  deletion-protection checks. They are SDK shorthands over ordinary conflict-checked Model and Graph reads, not
  Runtime-stored constraints. See the language-specific Graph article for final-state and multi-writer behavior.
- Relationships are temporal; graph reconstruction can pin a `stateIndex`.
- Same-type recursion is supported. A `Folder` may hold
  `@Parent(pathInParent = "folders") FolderId parentFolderId`; Fluxzero accepts an arbitrarily deep tree and atomically rejects
  a concrete cycle. This remains a relation between independent Models, not an embedded recursive object.

Inject parents and further ancestors into assertions, interceptors and applies:

```java
@AssertLegal
void assertOpen(
        Task task,
        @Association("tasks") Project parent,
        Portfolio grandparent) {
    // Read-only ancestor dependencies.
}
```

Use `@Association` when the relation/path or same-type target would otherwise be ambiguous.

Detailed contracts and examples: `/docs/sdk/models/graphs-java` and `/docs/sdk/models/graphs-kotlin`.

Every root and descendant in a materialized Graph retains its own serialized type and `@Revision`. The ordinary
serializer upcasts nodes independently and lazily; do not create a Graph-wide upcaster. Use
`@HandleDocument` and return the complete Graph only when evolved node JSON must be persisted
back into the derived projection. That operation must preserve the root, state boundary, nodes and placements and does
not modify direct Models, histories or relationships.

### Several parents in one relation

Use a collection when one relation can refer to several parents. Each distinct ID creates an ordinary Graph edge
with the same path and policies. Null or empty collections create no edges; null elements, raw or nested collections,
arrays and maps are rejected. List order does not define Graph child ordering. Typed IDs supply the element's Model
type; untyped IDs can use `@Parent(ParentModel.class)`, and polymorphic ID elements can use `types`.

```java
@Model
public record SharedDocument(
        @EntityId DocumentId documentId,
        @Parent(pathInParent = "documents", deleteOnParentDeletion = false)
        Set<ProjectId> projectIds) {}
```

Adding or removing IDs changes those edges atomically. Graph reads retain the usual relationship conflict checks.
A singular parent lookup must still be unambiguous; use plural navigation to inspect several parents. With cascade
enabled, deleting **any** owning parent deletes the child, even if other parents remain. Parent-scoped identity still
requires one unambiguous scope. Schedules and cascading assertions use every declared parent ID as well.

## Embedded members

Prefer separate Models for new domain state: each retains its own history as relationships evolve, while one
operation can still commit changes across Models atomically. `@Member` remains supported and is not deprecated.
`@Model` plus `@Member` is the intentional shared-stream option:

```java
@Model
public record Invoice(
        @EntityId InvoiceId invoiceId,
        @Member List<InvoiceLine> lines) {
}

public record InvoiceLine(
        @EntityId LineId lineId,
        BigDecimal amount) {
}
```

Choose this only if each line has no meaningful lifecycle outside its invoice: creation, every change, history,
retention and deletion all belong to the root. If any of those concerns can diverge, use a separate `@Model` plus
`@Parent`. A list-shaped field, frequent updates, or convenient whole-document storage is never sufficient reason to
use `@Member`.

A command adds, changes or removes a member by returning it from `@Apply`. It is handled automatically when it
addresses the owner with a typed ID. With an untyped owner ID the owner Model must be registered as a handler, as
Spring component scanning does; otherwise apply it with `Fluxzero.loadModel(ownerId).assertAndApply(command)`.
Scanning leaves the command out when a scanned `@Aggregate` holds the same member type.

```java
public record AddInvoiceLine(InvoiceId invoiceId, LineId lineId, BigDecimal amount) {
    @Apply
    InvoiceLine apply() {
        return new InvoiceLine(lineId, amount);
    }
}
```
