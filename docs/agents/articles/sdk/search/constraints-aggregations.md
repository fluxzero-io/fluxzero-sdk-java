Use this article when a query needs more than a simple exact match and page. Express filtering and aggregation in the
Fluxzero search builder so managed storage can execute it and tests can verify the exact constraint tree.

## Text, equality, range, and existence

```java
Search search = Fluxzero.search(KnowledgeEntry.class)
        .lookAhead(term, "title", "summary")
        .match(Visibility.PUBLISHED, true, "visibility")
        .between(10, 100, "score")
        .anyExist("ownerId", "teamId");
```

- `lookAhead` is prefix-oriented text matching; `query` is full-text query syntax.
- `match(value, true, paths...)` requests strict matching. A case-sensitive typed ID with a path is matched strictly by default.
- numeric range and existence constraints can inspect ordinary indexed document paths. Add `@Sortable` to paths used
  frequently for those filters so the runtime can use an index lookup; sorting by a custom property does require its
  sortable index.
- `matchFacet` is preferable for a field indexed with `@Facet`.

Do not accept unchecked query syntax directly from an untrusted caller when operators/wildcards are not part of the
product contract. Normalize or choose constrained builder operations.

### Know which text comparisons normalize

| Operation | String comparison |
| --- | --- |
| `match(id, path)` with a case-sensitive `Id<?>` | Strict: only the same functional ID matches |
| `match(value, paths...)` with another value, or without a path | Non-strict: trims, lowercases and removes diacritics from strings |
| `lookAhead(term, paths...)` | Normalized, prefix-oriented text matching, not raw equality |
| `match(value, true, paths...)` | Strict: compares the raw string exactly, including case, accents and whitespace |
| `match(value, false, paths...)` | Non-strict for every value, including typed IDs |

For an indexed title `"Café"`, an ordinary `match("cafe", "title")` matches, but the strict version does not.
The same defaults apply to `MatchConstraint.match(...)` and to each element of a collection.

A `null` value or empty collection adds no condition. It is left out inside `any(...)` and `not(...)` too, so it never
makes them match every document or none.

- Pass the typed ID, not its string value: `match(sender.userId(), "ownerId")` cannot return documents of another user
  whose ID differs only in case or accents. A plain string needs `true` for that guarantee.
- `match(id)` without a path searches the text of the whole document and ignores case and accents. Pass a path to
  compare exactly. An explicit `true` without a path is exact too, but older Runtime versions may ignore that `true`.
- `facetStats()` and `fetchHistogram()` do not check a `match` with a path against the documents. They may also count
  documents that `fetch()` and `count()` leave out, such as those of another user whose ID differs only in case.
- An ID declared case-insensitive, with `super(id, false)`, keeps matching every case variant. It then also ignores
  accents, so do not use such an ID to separate the data of different users.
- A property declared as `Id<?>` or as an abstract ID type is stored as an object. Match its `id`, for example
  `match(ownerId, "ownerId/id")`.

Use strict matching for enums and other exact values where that is the contract; do not describe every search operation
as case/accent-insensitive. Test normalized case/accent variants and strict mismatches through `whenSearching(...)`.

## Interval overlap and explicit extrema

`fluxzero.search.collectionValues=true` (environment `FLUXZERO_SEARCH_COLLECTION_VALUES`) or defaults `2026.10.09`
selects interval overlap: `max >= lower && min < upper`, lower inclusive and upper exclusive.
Both `[10,100]` and `[40,60]` match `between(30,70,"prices")`; gaps are ignored. Empty/reversed query ranges and
missing/empty/null-only fields do not match.
Use `constraint(SearchValue.max("prices").below(70))` for an explicit maximum in Java or Kotlin.
Use `whereChild(...)` for several predicates on the same child. Exact matching and returned Graph content are unchanged.
Comparisons reuse existing sortable numeric precision/range and lowercase, accent-removal and trimming rules.
The dedicated false override preserves compatibility behavior even on new defaults. Reindex existing indexed documents through the application; see [search maintenance](../operations/search-maintenance.md). Live Graph evaluation keeps its existing
composition boundary. Annotated materialized paths remain SQL evaluated; a row without a minimum falls back to its existing maximum, including explicit MIN. Partial reindexing affects each row independently.

## Time windows

`since`, `before`, `inLast`, `beforeLast`, and `inPeriod` filter the indexed document timestamps:

```java
List<KnowledgeEntry> recent = Fluxzero.search(KnowledgeEntry.class)
        .inPeriod(windowStart, windowEnd)
        .sortByTimestamp(true)
        .fetch(100, KnowledgeEntry.class);
```

Use injected/fixture time for relative windows. Confirm inclusive/exclusive boundaries when product behavior depends on
an exact instant; do not assume a date boundary from a small happy-path test.

## Logical grouping

```java
Search filtered = Fluxzero.search(KnowledgeEntry.class)
        .all(
                MatchConstraint.match("PUBLISHED", true, "visibility"),
                AnyConstraint.any(
                        MatchConstraint.match("REFERENCE", true, "kind"),
                        MatchConstraint.match("GUIDE", true, "kind")))
        .not(MatchConstraint.match(true, true, "archived"));
```

Keep the logical tree visible in one query method. A sequence of builder constraints is normally an AND; use `any` or
`not` only where the product rule says so.

## Projections and aggregations

Use `includeOnly(...)` or `exclude(...)` to shape returned documents without fetching protected/internal fields. This
is response shaping, not authorization; enforce visibility before returning the result.

Available terminal operations include `count`, field `aggregate`, grouped aggregation, facet statistics, timestamp
histograms, and their async variants. Return a `CompletableFuture` directly from an async query handler when no further
synchronous work is required:

```java
@HandleQuery
CompletableFuture<Long> count(CountVisibleEntries query) {
    return Fluxzero.search(KnowledgeEntry.class)
            .match(query.visibility(), true, "visibility")
            .countAsync();
}
```

Do not call `.join()` inside an otherwise asynchronous handler. Test direct search constraints with
`whenSearching(...)`, then test the public query mapping separately.

### Asynchronous terminal operations

The following are futures of the public result, not another search builder:

| Call | Future value |
| --- | --- |
| `Search<R>.fetchAsync(maxSize)` | `List<R>` |
| `search.fetchAsync(maxSize, DocumentType.class)` | `List<DocumentType>` |
| `search.countAsync()` | `Long` |
| `search.aggregateAsync(fields...)` | `Map<String, FieldStats>` |
| `search.groupBy(paths...).aggregateAsync(fields...)` | `Map<Group, Map<String, FieldStats>>` |
| `search.groupBy(paths...).countAsync()` | `Map<Group, Long>` |
| `search.facetStatsAsync()` | `List<FacetStats>` |

`FieldStats` is `io.fluxzero.common.api.search.DocumentStats.FieldStats`; `Group` and `FacetStats` are in
`io.fluxzero.common.api.search`. Statistics operations are not supported for relationship queries or live Graph
composition. Use the ordinary document-search route for these aggregates; an async method does not change that limit.

```java
record FindVisibleEntries(String visibility) implements Request<List<KnowledgeEntry>> {}

@HandleQuery
CompletableFuture<List<KnowledgeEntry>> find(FindVisibleEntries query) {
    return Fluxzero.search(KnowledgeEntry.class)
            .match(query.visibility(), true, "visibility")
            .fetchAsync(50);
}
```

```kotlin
data class FindVisibleEntries(val visibility: String) : Request<List<KnowledgeEntry>>

@HandleQuery
fun find(query: FindVisibleEntries): CompletableFuture<List<KnowledgeEntry>> =
    Fluxzero.search(KnowledgeEntry::class.java)
        .match(query.visibility, true, "visibility")
        .fetchAsync(50)
```

These methods belong to an ordinary production-discovered handler, such as a Spring `@Component`, or an explicitly
registered handler outside Spring. `Request<R>` declares the unwrapped value even when the handler returns a future.

### Instant comparison in the collection-value profile

`Instant` fields use the existing fixed-millisecond timestamp comparison both with and without `@Sortable`.
A whole second compares as `.000Z`; serialized nanoseconds remain in the document but comparison retains the
existing millisecond precision. This changes comparison keys only, not the document format or stored timestamp text.

Unannotated document entries retain no Java type information: valid uppercase UTC ISO text is interpreted as a
timestamp in this profile, including a literal `String` with that exact content. This guarantee concerns `Instant`
fields; annotated `String` fields keep their existing normalized text indexes. Lowercase, offset-form and invalid
ISO strings are ordinary text. Use consistently typed `Instant` fields for timestamp comparison.
