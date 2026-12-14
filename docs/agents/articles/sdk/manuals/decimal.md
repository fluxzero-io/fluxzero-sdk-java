# Money and other exact decimal values

`io.fluxzero.common.Decimal`

## Purpose

`Decimal` is a `BigDecimal` that compares as expected: two values with the same number are equal, so
`new Decimal("12.5").equals(new Decimal("12.50"))` is `true`. A record with a `Decimal` therefore compares well in
a test, where one with a `BigDecimal` does not. Use it for money, rates and other values that must not pick up
the rounding errors of a `double`.

```java
public record Price(@NotNull @PositiveOrZero Decimal amount, @NotBlank String currency) {
    Price times(int quantity) {
        return new Price(amount.multiply(new Decimal(quantity)), currency);
    }
}
```

It calculates like `BigDecimal`, with the same methods: `add`, `subtract`, `multiply`, `divide`, `setScale`,
`compareTo`. In JSON it is an exact string, `{"amount":"12.50","currency":"EUR"}`; a plain number is read as well.
The numeric constraints, such as `@Positive`, `@DecimalMax` and `@Range`, work on it. With `@Sortable` on the
field a search can sort on it and filter by range.

## Edge cases

- **Start from text, not from a `double`.** `new Decimal(0.1)` is `0.1000000000000000055511151231257827…`; write
  `new Decimal("0.1")`.
- **Give a division its scale and rounding.** `a.divide(b)` throws an `ArithmeticException` when the result does
  not end, such as 10 / 3. Write `a.divide(b, 2, RoundingMode.HALF_UP)`.
- **The scale is kept for display.** `12.50` prints and serializes as `12.50`, although it equals `12.5`.

## Do not

| Do not | Use instead |
| --- | --- |
| `double`, `float` or a number of cents in a `long` for money | `Decimal` |
| `BigDecimal` in a payload, a Model or a value | `Decimal`; `toBigDecimal()` for a library that needs one |
| A money class or a rounding utility of your own | A value record with a `Decimal` and a currency |

## Types

```java
import io.fluxzero.common.Decimal;
import java.math.RoundingMode;
```

## More

The Javadoc of `io.fluxzero.common.Decimal` lists every method.
