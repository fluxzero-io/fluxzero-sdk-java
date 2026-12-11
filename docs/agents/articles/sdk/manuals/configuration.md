# Read configuration values

`io.fluxzero.sdk.configuration.ApplicationProperties`

## Purpose

An application has values that differ per environment: the URL of another party, a token, a limit, a switch.
`ApplicationProperties` reads them from one place, whatever their source: an environment variable, a system
property or a properties file. The code names the property and does not know where the value comes from.

## Read a value

```java
String url = ApplicationProperties.requireProperty("partner.base-url");
String greeting = ApplicationProperties.getProperty("shop.greeting", "Welcome");
int maxItems = ApplicationProperties.getIntegerProperty("shop.max-items", 50);
```

| Need | Use |
| --- | --- |
| A value that must be there | `requireProperty(name)`; it fails when the value is missing |
| A value with a standard | `getProperty(name, standard)` |
| A value that may be missing | `getProperty(name)`; `null` when it is missing |
| A number or a switch | `getIntegerProperty(name, standard)`, `getBooleanProperty(name, standard)` |

The property `partner.base-url` is set in `application.properties`, or as the environment variable
`PARTNER_BASE_URL`. An environment variable wins over a system property, and both win over the properties files.

## In a test

```java
TestFixture.create(new Greeter())
        .withProperty("shop.greeting", "Hi")
        .whenQuery(new GetGreeting())
        .expectResult("Hi");
```

## Options

- **Per environment.** `application-<environment>.properties` holds the values of one environment and wins over
  `application.properties`. The environment variable `ENVIRONMENT` chooses the file.
- **A secret in a file.** A value that starts with `encrypted|` is decrypted when it is read; the code reads it
  like any other value. The key is in the environment variable `ENCRYPTION_KEY`, and
  `ApplicationProperties.encryptValue(value)` makes the encrypted value. See
  `/docs/sdk/configuration/encrypted-properties`.
- **A value in an annotation.** `${name}` and `${name:standard}` in the text of an annotation, such as
  `@Periodic(cron = "${poll.cron:0 * * * *}")`.
- **A value in a text.** `ApplicationProperties.substituteProperties("Welcome to ${shop.name}")`.

## Edge cases

- **An empty value is a value.** A property that is set to nothing is present: `requireProperty` gives the empty
  text and the standard is not used. Check for blank where blank is wrong.
- **Encrypting without a key.** Without `ENCRYPTION_KEY`, `encryptValue` gives `encrypted|no-op|` followed by
  the plain value: nothing is encrypted. Check that the result does not hold the value before it is stored. A
  value that was encrypted with another key fails when it is read.
- **A value in a test wins.** `withProperty` in a fixture wins over an environment variable and a system property.
- **A missing switch.** `getBooleanProperty(name)` without a standard gives `false`.
- **Where a value is read.** Read a value in the handler or in the payload that needs it. `@Apply` runs again
  when a Model is loaded and would then use the value of that moment; pass the value in the command.
- **Secrets.** A secret does not go into a payload, a result or a log line: all of those are stored.

## Do not

| Do not | Use instead |
| --- | --- |
| Read `System.getenv`, `System.getProperty` or a properties file yourself | `ApplicationProperties` |
| Inject values with `@Value` or a settings bean | `ApplicationProperties` where the value is needed |
| Put a URL, a token or a limit in the code | A property |
| Put a secret as plain text in a properties file | An encrypted value, or the secrets of the environment |
| Read a property in `@Apply` | Pass the value in the command |
| Write a properties class per feature | `ApplicationProperties` |

## Types

```java
import io.fluxzero.sdk.configuration.ApplicationProperties;
```

## More

`/docs/sdk/configuration/properties` describes reading and parsing in depth, `/docs/sdk/configuration` the order
of all sources, and `/docs/sdk/configuration/property-names` the names of the properties of Fluxzero itself.
