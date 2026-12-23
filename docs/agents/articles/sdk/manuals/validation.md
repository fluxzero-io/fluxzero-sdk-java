# Validation

`io.fluxzero.sdk.tracking.handling.validation.ValidationException`

## Purpose

Validation checks that a command or query is well-formed: every required value is there and every value has a
valid form. It needs nothing but the payload itself. It is declared with constraint annotations on the fields, and
it runs by itself before any rule, `@Apply` or handler sees the payload.

It is not for a check that needs a Model or the sender. Whether an order may still be cancelled is a rule
(`@AssertLegal`); whether this sender may do it is authorization.

## Constraints on a payload

```java
public record PlaceOrder(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @Apply
    Order apply(UserId customerId) {
        return new Order(orderId, customerId, details, OrderStatus.AWAITING_PAYMENT);
    }
}

public record OrderDetails(@NotBlank @Size(max = 200) String address, @Email String contactEmail,
                           @NotEmpty List<@Valid OrderLine> lines) {
}

public record OrderLine(@NotBlank String product, @Min(1) @Max(100) int quantity) {
}
```

A payload that fails is refused with a `ValidationException`. Its message names every field that failed, one per
line, such as `details address must not be blank`. Nothing is written for this: no validator call and no test of
the fields in `@Apply`.

| Need | Use |
| --- | --- |
| A value that must be there | `@NotNull`; `@NotBlank` for text; `@NotEmpty` for a list |
| A value in a value object | `@Valid` on the field, with the constraints in that record |
| Every element of a list | `List<@Valid OrderLine>` |
| A size, a range, a form | `@Size`, `@Min`, `@Max`, `@Positive`, `@Email`, `@Pattern` |
| A check over several fields | A method with `@AssertTrue` in the record |

The ID of the Model that a command is about always gets `@NotNull`.

## A check over several fields

```java
public record DeliveryWindow(@NotNull LocalDate from, @NotNull LocalDate until) {
    @AssertTrue(message = "The window must end after it starts")
    boolean endsAfterStart() {
        return !until.isBefore(from);
    }
}
```

The annotation decides; the method needs no special name. The constraints on the fields are checked first, so the
method uses both dates without a `null` check, and a missing date is reported once. The message is what the user
gets; for a message that depends on the values see `/docs/sdk/manuals/constraints`.

## Where the constraints go

Put the constraints of descriptive data on the value that holds it, such as `OrderDetails`. Every command that
carries the value then checks it. The command itself only has what is its own:
`@NotNull` on the ID and `@Valid` on the value.

## Edge cases

- **Order of the checks.** Authorization runs first, then validation, then the rules. An invalid command from a
  sender who may not send it is refused as not allowed.
- **Queries.** A query is validated in the same way, also when it answers itself.
- **Stored events.** An applied command that is already stored is not validated again when the Model is loaded. A
  constraint that is added later does not refuse what was already stored.
- **Null and the other constraints.** Most constraints accept `null`. Add `@NotNull` when the value is required;
  `@Email String contactEmail` alone allows a missing address.
- **Empty texts and spaces.** When Fluxzero reads a message, it removes the spaces around a text, and an empty text
  or one with only spaces becomes `null`. The synchronous fixture does not do that for a command that the test builds
  with a constructor; it does for a JSON file.

## Do not

| Do not | Use instead |
| --- | --- |
| Check fields with `if` in `@Apply`, `@AssertLegal` or a handler | A constraint on the field |
| Check in `@AssertLegal` what the payload alone can tell | A constraint, or `@AssertTrue` for several fields |
| Repeat the constraints of a value on every command | The constraints in the value, and `@Valid` on the field |
| Use validation for what needs the Model or the sender | `@AssertLegal`; see `/docs/sdk/manuals/assert-legal` |
| Test every constraint of every command | One test that shows that an invalid command is refused; the constraints themselves are declarations |

## Types

```java
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
```

## More

Validation groups, custom constraints and validating by hand are in `/docs/sdk/validation`.
