# Change a command before it is applied

`io.fluxzero.sdk.persisting.eventsourcing.InterceptApply`

## Purpose

What a command asks is not always what must be recorded. One command with five tags is five facts, and a
command to discontinue a product may come down to a rename. `@InterceptApply` looks at a command before it is
applied and decides what is recorded: the command as it is, another one, several, or nothing. The event log then
holds what happened and not what was asked.

## One command, several events

```java
public record TagProduct(@NotNull ProductId productId, List<String> tags) {
    @InterceptApply
    List<AddTag> perTag(Product product) {
        return tags.stream().distinct()
                .filter(tag -> !product.details().tags().contains(tag))
                .map(tag -> new AddTag(productId, tag))
                .toList();
    }
}
```

`TagProduct` has no `@Apply` and is not recorded itself. Each `AddTag` is an event with its own `@Apply`, and a
later one sees the Model as the earlier ones left it. They are stored together: when a rule refuses one of them,
none is stored.

| The method returns | What is recorded |
| --- | --- |
| `this` | The command as it is |
| A payload of another type | That payload, with its own `@InterceptApply`, `@AssertLegal` and `@Apply` |
| A list | Each item in order, each with its own rules and `@Apply` |
| Another instance of the same type | That instance, such as the command with the code in capitals |
| `null` or an empty list | Nothing: no event, and the sender gets no error |

## A command that is corrected

```java
public record ChangeProductCode(@NotNull ProductId productId, @NotBlank String code) {
    @InterceptApply
    ChangeProductCode inCapitals() {
        return new ChangeProductCode(productId, code.toUpperCase(Locale.ROOT));
    }

    @Apply
    Product apply(Product product) {
        return product.withDetails(product.details().withCode(code));
    }
}
```

The event is the corrected command. A change to the code that the product already has needs no
`@InterceptApply`: a Model records no event for an `@Apply` that changes nothing.

## Options

- **Publish the command as well.** `@InterceptApply(input = InterceptedInput.PUBLISH)` also publishes the command,
  before what replaces it, without storing it. A handler of the command gets it, and a rebuild of the Model never
  sees it. Use it for a command that handlers need but the Model must not keep, such as one with a value that may
  not stay; see `/docs/sdk/manuals/protected-data`.

## Edge cases

- **The Model does not exist.** A method with a Model parameter needs the Model: for a missing Model the command
  fails with `Not found`. Mark the parameter `@Nullable` when the Model may be missing.
- **The rules of the command that is replaced.** With the newest defaults its `@AssertLegal` methods are checked
  before the method runs, also when the method then returns `null`; the setting is
  `fluxzero.interceptApply.assertCurrent`. Each payload that is returned always has its own rules checked.
- **The same type again.** A returned instance of the same type does not go through the same method again, so a
  method that corrects its own command does not loop.
- **A command that is left out is not an event.** A handler of the event does not run and `expectNoEvents()`
  holds. The sender cannot see the difference with a command that was applied.

## Do not

| Do not | Use instead |
| --- | --- |
| Return `null` for a command that changes nothing | Nothing: an `@Apply` that changes nothing gives no event |
| Change the Model in `@InterceptApply` | `@Apply` of what the method returns |
| Refuse a command by returning `null` | `@AssertLegal`, so the sender gets the error |
| Send commands, publish events or call another party from the method | A handler of the event |
| Give a command one `@Apply` that does the work of several facts | A list of payloads, one per fact |
| Add `@InterceptApply` to every command "to be sure" | Only where what is asked differs from what happens |
| Call the method in a test | Send the command and expect the events |

## Types

```java
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import jakarta.annotation.Nullable;
```

## More

The order of the checks and the settings are in `/docs/sdk/entities/intercept-apply`. An event next to the
command for a value that may not stay is in `/docs/sdk/manuals/protected-data`.
