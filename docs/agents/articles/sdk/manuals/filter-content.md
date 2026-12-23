# Show each user what they may see

`io.fluxzero.sdk.common.serialization.FilterContent`

## Purpose

Different users may see different parts of the same data: a customer their own invoices, a manager all of them
with the internal notes. `@FilterContent` puts that decision on the type that is shown, once. Every query that
returns the type then gives each user their own view, and no query has to repeat the rule.

## A type that filters itself

```java
@With
public record Invoice(InvoiceId invoiceId, UserId customerId, int total, String internalNote) {
    @FilterContent
    Invoice filter(Sender sender) {
        if (sender.hasRole(Role.MANAGER)) {
            return this;
        }
        return sender.userId().equals(customerId) ? withInternalNote(null) : null;
    }
}

public class Invoices {
    @HandleQuery
    @FilterContent
    List<Invoice> handle(FindInvoices query) {
        return Fluxzero.search(Invoice.class).fetch(100);
    }
}
```

The method on the type says what the user sees. The annotation on the handler switches the filter on for its
result.

| The method returns | The user gets |
| --- | --- |
| `this` | The whole value |
| A changed copy | That copy, such as the value without a field |
| `null` | Nothing: the value is taken out of the list or map it is in |

The filter works through the whole result: also for an `Invoice` inside a list, a map or another object.

## Options

- **Switch on for more than one method.** `@FilterContent` on the handler class filters every result of the
  class, and in `package-info.java` every result of the package and the packages below it.
- **The value it is part of.** A second parameter of the type of the whole result gives the root:
  `Line filter(Sender sender, Order root)`.
- **By hand.** `Fluxzero.filterContent(value, user)` filters a value outside a handler result.

## Edge cases

- **A handler without the annotation.** Its result is not filtered, also when the type has a filter method.
  Switch the filter on for the package of the queries, so that no query is forgotten.
- **Counts next to a list.** The filter takes items out of a list, but a count that is stored as a field of
  the same result is not changed. Make the count a method that takes it from the list:
  `@JsonProperty int count() { return invoices.size(); }`. A total over more than the page comes from the search,
  with the same restriction as the list; a count per category comes from a `@Facet`. See
  `/docs/sdk/manuals/search`.
- **Without a user.** A query that the application sends itself has the system user as its sender, and the
  filter decides for that user as for any other.
- **Not authorization.** The filter decides what is shown, not who may ask. Who may send a query is in
  `/docs/sdk/manuals/authorization`.

## Do not

| Do not | Use instead |
| --- | --- |
| Repeat in every query what a user may see | One `@FilterContent` method on the type |
| Make a second type per role | One type that filters itself |
| Fetch everything and let the filter pick the few items of the user | A constraint in the search, and the filter for the fields |
| Use the filter to refuse a query | `@RequiresRole`, or `@AssertLegal` for ownership |

## Types

```java
import com.fasterxml.jackson.annotation.JsonProperty;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.FilterContent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import lombok.With;
```

## More

Filtering a Graph with its children is described in the Javadoc of `FilterContent`, and the place of the filter
next to validation and authorization in `/docs/sdk/validation`.
