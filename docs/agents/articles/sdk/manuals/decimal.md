# Money and other exact decimal values

`io.fluxzero.common.Decimal`

## Purpose

An amount of money, a rate or a measured quantity must not pick up rounding errors: with `double`, `0.1 + 0.2` is
`0.30000000000000004`. `Decimal` is the exact decimal type of the SDK. It calculates like `BigDecimal`, and it
fits a Fluxzero application where `BigDecimal` does not: two values that are numerically equal are equal, so a
record with a `Decimal` compares as expected in a test, and it is written to JSON as an exact string.

## A value with a Decimal

```java
public record Price(@NotNull @PositiveOrZero Decimal amount, @NotBlank String currency) {
    Price times(int quantity) {
        return new Price(amount.multiply(new Decimal(quantity)), currency);
    }
}

public record OrderLine(@NotBlank String product, @Min(1) int quantity, @NotNull @Valid Price unitPrice) {
    Price total() {
        return unitPrice.times(quantity);
    }
}
```

In JSON a price is `{"amount":"12.50","currency":"EUR"}`. A test file and a request body give the amount in the
same way; a plain number such as `12.5` is read as well.

| Need | Use |
| --- | --- |
| A value from text or a whole number | `new Decimal("12.50")`, `new Decimal(3)`, `Decimal.ZERO`, `Decimal.ONE` |
| Add, subtract, multiply | `a.add(b)`, `a.subtract(b)`, `a.multiply(b)`; each returns a new `Decimal` |
| Divide | `a.divide(b, 2, RoundingMode.HALF_UP)`: always give the scale and the rounding |
| Round to cents | `a.setScale(2, RoundingMode.HALF_UP)` |
| Compare | `a.compareTo(b) < 0`; `a.equals(b)` for the same number |
| Add up a list | `amounts.stream().reduce(Decimal.ZERO, Decimal::add)` |
| A bound on the value | `@Positive`, `@PositiveOrZero`, `@Min`, `@Max`, `@DecimalMin`, `@DecimalMax`, `@Digits`, `@Range` |
| Search or sort on the value | `@Sortable` on the field and `Fluxzero.search(Wallet.class).between(12, 13, "balance")`; the document holds it as a number |
| A `BigDecimal` for a library that needs one | `a.toBigDecimal()`, and `new Decimal(bigDecimal)` for the way back |

## Edge cases

- **Equal numbers are equal.** `new Decimal("12.5").equals(new Decimal("12.50"))` is `true` and both have the same
  hash, where two such `BigDecimal` values are not equal. An expected event with `2.5` matches a published one with
  `2.50`.
- **The scale is kept for display.** `new Decimal("12.50")` prints and serializes as `12.50`; adding `2.5` gives
  `15.00`.
- **Never start from a `double`.** `new Decimal(0.1)` is
  `0.1000000000000000055511151231257827021181583404541015625`. Use the text form, `new Decimal("0.1")`.
- **A division that does not end throws.** `Decimal.TEN.divide(new Decimal("3"))` throws an `ArithmeticException`.
  With a scale and a rounding it gives `3.33`.
- **Not equal to other number types.** `Decimal.ONE.equals(1)` is `false`. Compare a `Decimal` with a `Decimal`.
- **Null passes the constraints.** Add `@NotNull` for a required amount.

## Do not

| Do not | Use instead |
| --- | --- |
| `double` or `float` for money, a rate or a quantity | `Decimal` |
| `BigDecimal` in a payload, a Model or a value | `Decimal`; convert at the edge with `toBigDecimal()` when a library asks for it |
| Store an amount as a number of cents in a `long` | `Decimal` |
| Write a money class or a rounding utility | A value record with a `Decimal` and a currency, and `setScale` |
| `new Decimal(0.1)` | `new Decimal("0.1")` |
| `a.divide(b)` without scale and rounding | `a.divide(b, 2, RoundingMode.HALF_UP)` |

## Types

```java
import io.fluxzero.common.Decimal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.RoundingMode;
```

## More

Every method of `BigDecimal` has a counterpart; see the Javadoc of `io.fluxzero.common.Decimal`. The constraints
are in `/docs/sdk/manuals/validation` and `/docs/sdk/manuals/constraints`, ranges and sorting in
`/docs/sdk/manuals/search`.
