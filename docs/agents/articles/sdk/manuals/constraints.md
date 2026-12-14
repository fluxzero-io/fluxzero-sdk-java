# Constraints that come with the SDK

`io.fluxzero.sdk.tracking.handling.validation.constraints`

## Purpose

A constraint says what a well-formed command or query is: which values must be there and which form they have.
Fluxzero checks the constraints of a request by itself, before a rule (`@AssertLegal`), `@Apply` or a handler sees
it. A request that fails is refused with a `ValidationException` and nothing else happens. The basics, with the
Jakarta constraints such as `@NotNull` and `@Size`, are in `/docs/sdk/manuals/validation`.

This manual is about what comes on top of that: the six constraints that the SDK adds, a check over several
fields, the message that the user gets, and a constraint of your own.

A constraint looks only at the payload. A check that needs a Model or the sender, such as whether an order may
still be changed, is a rule; see `/docs/sdk/manuals/assert-legal`.

## Constraints on the details of a command

```java
public record RegisterProduct(@NotNull ProductId productId, @NotNull @Valid ProductDetails details) {
    @Apply
    Product apply() {
        return new Product(productId, details);
    }
}

public record ProductDetails(@NotBlank @Length(min = 2, max = 20) String name,
                             @NotNull @Range(min = 0, max = 1000) Decimal price,
                             @URL(protocol = "https") String website,
                             @UniqueElements List<@Length(max = 10) String> tags,
                             @NotNull @Range(min = 1, max = 100) Integer minimumOrder,
                             @NotNull @Range(min = 1, max = 100) Integer maximumOrder) {
    @AssertTrue(message = "The maximum order must be at least the minimum order")
    boolean maximumNotBelowMinimum() {
        return maximumOrder >= minimumOrder;
    }

    @Null(message = "${validatedValue}")
    String tagProblem() {
        return tags != null && tags.size() > 5 ? "A product has at most 5 tags, not " + tags.size() : null;
    }
}
```

The constraints are on the details value and not on the command. The command only has `@NotNull` on the ID and
`@NotNull @Valid` on the details, so every command that carries `ProductDetails` checks it in the same way; see
`/docs/sdk/manuals/model`.

| Need | Use | Message |
| --- | --- | --- |
| Text of a certain length | `@Length(min = 2, max = 20)` | `length must be between 2 and 20` |
| A number between two bounds, both included | `@Range(min = 1, max = 100)` on an `int`, `long`, `Decimal` or `BigDecimal` | `must be between 1 and 100` |
| A URL | `@URL`; add `protocol`, `host` or `port` to require one | `must be a valid URL` |
| A UUID | `@UUID`; `@UUID(version = 4)` for one version | `must be a valid UUID` |
| A list or set without doubles | `@UniqueElements` | `must only contain unique elements` |
| A card number that passes its check digit | `@CreditCardNumber` | `must be a valid credit card number` |
| Every element of a list | The constraint inside the type: `List<@Length(max = 10) String>` | `element length must be between 0 and 10` |

## A check over several fields

| Need | Use |
| --- | --- |
| A check with a fixed message | A method with `@AssertTrue(message = "...")` that returns `true` when the values are right |
| A check whose message depends on the values | A method with `@Null(message = "${validatedValue}")` that returns `null` when the values are right, and the message otherwise |

`${validatedValue}` stands for what the method returned, so the method writes its own message: with six tags the
user gets `A product has at most 5 tags, not 6`. The annotation decides; the method needs no special name.

The constraints on the fields are checked before the methods. A method therefore needs no check for a field that
has its own constraint: `maximumNotBelowMinimum` uses both numbers without a `null` check, because they have
`@NotNull`. A command without them is refused with `details minimumOrder must not be null` and
`details maximumOrder must not be null`, and the method reports nothing. A field without `@NotNull`, such as
`tags`, can still be `null` in a method.

## The message

The messages are for the end user. Every failed constraint gives one line, and the lines together are the message
of the `ValidationException` that the sender gets.

| The constraint has | The line is |
| --- | --- |
| No `message` | The path of the field and the standard text: `details name length must be between 2 and 20` |
| `message = "..."` | That text as it is, without the path. Write a whole sentence that names what is wrong |

After a web request the `WebResponseMapper` of the SDK turns a `ValidationException` into status 400 with the
message as body, so an endpoint writes nothing for it; see `/docs/sdk/manuals/web`. A screen that shows a message
next to its field reads `ValidationException.getViolationSummaries()`: each entry has the `path`, such as
`details.name`, and the `message`.

## A constraint of your own

Write one only for a form that returns in several payloads and that no constraint above covers. It is an
annotation and a validator class:

```java
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = PostcodeValidator.class)
public @interface Postcode {
    String message() default "must be a Dutch postcode";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}

public class PostcodeValidator implements ConstraintValidator<Postcode, String> {
    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return value == null || value.matches("[1-9][0-9]{3} ?[A-Z]{2}");
    }
}

public record Address(@NotBlank String street, @Postcode String postcode) {
}
```

A wrong postcode is reported as `postcode must be a Dutch postcode`. For a form that one value needs, a
`@Pattern` on the field or a method as above is enough.

## Other ways to validate

| Need | Use |
| --- | --- |
| Check an object that is not a payload, such as a value read from another system | `ValidationUtils.assertValid(object)`, which throws the `ValidationException` |
| Ask without an error | `ValidationUtils.isValid(object)`, or `checkValidity(object)` for the error as an `Optional` |
| A payload that is checked with another set of constraints | `@ValidateWith(Draft.class)` on the payload and `groups = Draft.class` on its constraints |

With `@ValidateWith(Draft.class)` only the constraints of that group run. A constraint without `groups` on the same
payload is then not checked.

## Edge cases

- **Only requests are checked by themselves.** A command, a query and the body of a web request are refused when
  they are not valid. An event that is published with `Fluxzero.publishEvent` is not checked: its handler is
  called with the invalid payload.
- **A method only reads.** After a field has failed, a method can still be called to collect more messages; an
  exception that it throws is then ignored. So a method does nothing but compare and return.
- **Null passes.** Every constraint here accepts `null`. Add `@NotNull` or `@NotBlank` when the value is required.
- **A URL needs a scheme.** `example.com/lamp` is refused; `http://example.com/lamp` passes. With
  `protocol = "https"` an `http` address is refused.
- **A UUID in upper case passes.** `@UUID(version = 4)` refuses a UUID of another version.
- **A card number with spaces is refused.** `@CreditCardNumber(ignoreNonDigitCharacters = true)` accepts
  `4111 1111 1111 1111`.
- **`@Length` counts characters of text.** For the number of elements of a list use `@Size`.
- **`@Range` takes whole numbers as bounds.** A `Decimal` of `1000.01` fails `@Range(max = 1000)`. For a bound with
  decimals use `@DecimalMin` and `@DecimalMax`.

## Do not

| Do not | Use instead |
| --- | --- |
| Write a `@Pattern` for a URL or a UUID | `@URL`, `@UUID` |
| Compare a list with a set in `@AssertTrue` to find doubles | `@UniqueElements` |
| Write a validator class for a form that one value has | `@Pattern` on the field, or an `@AssertTrue` method |
| Put a constraint on every field of a command | The constraints in the details value, and `@NotNull @Valid` on that field |
| Repeat in a method what a constraint on a field already checks | Nothing; the fields are checked first |
| Build the message of a check in a handler or an endpoint | `@Null(message = "${validatedValue}")` on a method that returns the message |
| Catch a `ValidationException` in an endpoint to make a 400 | Nothing; it becomes a 400 by itself |
| Write a message for developers, with class or field names | A sentence that the end user understands |
| Add another validation library for these constraints | The constraints of the SDK; they have the same names as the common ones |
| Call `ValidationUtils.assertValid` on a payload in its handler | Nothing; a payload is validated before it is handled |

## Types

```java
import io.fluxzero.common.Decimal;
import io.fluxzero.sdk.tracking.handling.validation.ValidateWith;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.constraints.CreditCardNumber;
import io.fluxzero.sdk.tracking.handling.validation.constraints.Length;
import io.fluxzero.sdk.tracking.handling.validation.constraints.Range;
import io.fluxzero.sdk.tracking.handling.validation.constraints.URL;
import io.fluxzero.sdk.tracking.handling.validation.constraints.UUID;
import io.fluxzero.sdk.tracking.handling.validation.constraints.UniqueElements;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
```

## More

The Jakarta constraints and the order of the checks are in `/docs/sdk/manuals/validation`. What the validator of
the SDK supports and leaves out is in `/docs/sdk/validation/capabilities`.
