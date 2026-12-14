# Constraints that come with the SDK

`io.fluxzero.sdk.tracking.handling.validation.constraints`

## Purpose

The Jakarta constraints (`@NotNull`, `@Size`, `@Email` and the others in `/docs/sdk/manuals/validation`) cover most
fields. The SDK adds six for forms that would otherwise need a pattern or a validator of your own: a length, a
range, a URL, a UUID, a list without doubles and a card number. They are used in the same way and reported in the
same way.

## The six constraints

```java
public record RegisterProduct(@NotBlank @Length(min = 2, max = 20) String name,
                              @Range(min = 1, max = 100) int quantity,
                              @Range(min = 0, max = 1000) Decimal price,
                              @URL(protocol = "https") String website,
                              @UUID String externalId,
                              @UniqueElements List<String> tags,
                              List<@Length(max = 3) String> codes) {
}
```

A payload that fails is refused with a `ValidationException`, with one line per field, such as
`name length must be between 2 and 20`.

| Need | Use | Message |
| --- | --- | --- |
| Text of a certain length | `@Length(min = 2, max = 20)` | `length must be between 2 and 20` |
| A number between two bounds, both included | `@Range(min = 1, max = 100)` on an `int`, `long`, `Decimal` or `BigDecimal` | `must be between 1 and 100` |
| A URL | `@URL`; add `protocol`, `host` or `port` to require one | `must be a valid URL` |
| A UUID | `@UUID`; `@UUID(version = 4)` for one version | `must be a valid UUID` |
| A list or set without doubles | `@UniqueElements` | `must only contain unique elements` |
| A card number that passes its check digit | `@CreditCardNumber` | `must be a valid credit card number` |
| Every element of a list | The constraint inside the type: `List<@Length(max = 3) String>` | `codes element length must be between 0 and 3` |

Each one takes `message = "..."` for a text of your own. Such a text is reported as it is, without the name of the
field in front, so write a whole sentence that names the field:
`@Length(max = 3, message = "The code has at most 3 characters")`. The path of the field stays available in
`ValidationException.getViolationSummaries()`.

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

A wrong postcode is reported as `postcode must be a Dutch postcode`. For a form that one payload needs, a
`@Pattern` on the field or an `@AssertTrue` method is enough.

## Other ways to validate

| Need | Use |
| --- | --- |
| Check an object that is not a payload, such as a value read from another system | `ValidationUtils.assertValid(object)`, which throws the `ValidationException` |
| Ask without an error | `ValidationUtils.isValid(object)`, or `checkValidity(object)` for the error as an `Optional` |
| A payload that is checked with another set of constraints | `@ValidateWith(Draft.class)` on the payload and `groups = Draft.class` on its constraints |

With `@ValidateWith(Draft.class)` only the constraints of that group run. A constraint without `groups` on the same
payload is then not checked.

## Edge cases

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
| Write a validator class for a form that one payload has | `@Pattern` on the field, or an `@AssertTrue` method |
| Add another validation library for these constraints | The constraints of the SDK; they have the same names as the common ones |
| Call `ValidationUtils.assertValid` on a payload in its handler | Nothing; a payload is validated before it is handled |

## Types

```java
import io.fluxzero.common.Decimal;
import io.fluxzero.sdk.tracking.handling.validation.ValidateWith;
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
```

## More

The Jakarta constraints and the order of the checks are in `/docs/sdk/manuals/validation`. What the validator of
the SDK supports and leaves out is in `/docs/sdk/validation/capabilities`.
