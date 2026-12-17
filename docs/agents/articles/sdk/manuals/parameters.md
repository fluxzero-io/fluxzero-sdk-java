# What a method can receive

## Purpose

A handler method, an `@Apply` method and an `@AssertLegal` method ask for what they need by declaring a parameter.
The SDK fills it in from the message. Nothing is looked up by hand, and nothing that the SDK knows is put in the
payload.

```java
@HandleCommand
String handle(SendReceipt command, Order order, UserId senderId, Instant timestamp) {
    ...
}
```

## What is available

| Need | Parameter |
| --- | --- |
| The payload | Its type, or an interface or superclass of it. Not needed in a method inside the payload |
| The Model that the message is about | The Model type; found by the ID in the payload with the same name as the ID field of the Model |
| The owner of that Model | The type of the owner; found through `@Parent` |
| A Model with the Models around it | `Graph<T>`; see `/docs/sdk/manuals/graph` |
| A Model under another name in the payload | `@Association("fromOrderId") Order from` |
| Who sent the message | `Sender`, the user type of the application |
| The ID of who sent it | `UserId`, the ID type that the application marks with `@SenderId` |
| When the message was sent | `Instant` |
| Extra data that travels with the message | `Metadata`, read with `metadata.get("channel")` |
| The whole message, with its ID | `Message` |
| A value that may be absent | `@Nullable` on the parameter |

The order of the parameters is free.

## Per kind of method

| | Handler class | In the payload | `@Apply` | `@AssertLegal` |
| --- | --- | --- | --- | --- |
| Payload | A parameter | The record itself | The record itself, or first parameter on the Model | The record itself, or a parameter on the Model |
| A missing Model | See below | See below | `Not found`; see `/docs/sdk/manuals/apply` | The rule is skipped for a creating command; see `/docs/sdk/manuals/assert-legal` |

A parameter of a Model type that cannot be filled in is treated differently by each:

- a handler of an event, notification or schedule is not called; this is logged;
- a handler of a command, query or web request refuses with `Not found`;
- with `@Nullable`, each of them is called with `null`.

## Extra data with a message

```java
Fluxzero.sendCommandAndWait(new Message(new SendReceipt(orderId, email), Metadata.of("channel", "web")));
```

Metadata is for data about the message, such as the channel it came through. Data that the feature needs belongs in
the payload. The sender and the time already travel with every message and never have to be added.

Every message that a handler sends also gets, by itself, the data that says where it came from:
`$correlationId` is the ID of the message that the handler was handling, `$traceId` the ID of the first message of
the chain, and `$trigger` the type of the handled message. `Fluxzero.currentCorrelationData()` gives the same
data inside a handler, for a log line or a call to another system.

## Edge cases

- **The sender in a replayed event.** `UserId` in `@Apply` is the user that sent the command, also when the event
  is replayed later. It is safe to store it in the Model.
- **A message without a sender.** A message that the application sends itself, without a user, has the system
  user as its sender. Only a message that comes in from outside without a user, such as a web request that is not
  signed in, has none: `Sender` and `UserId` are then `null`. Declare them `@Nullable` where that can happen.
- **The time.** `Instant` is the time of the message, not the time that the handler runs. For "now" in a handler
  that runs later, use `Fluxzero.currentTime()`.
- **Two parameters of the same Model type.** The one that is found under another name gets `@Association` with
  that name; see `/docs/sdk/manuals/apply`.

## Do not

| Do not | Use instead |
| --- | --- |
| Put the sender's user ID or the time in the payload | A `UserId` and an `Instant` parameter |
| Call `Fluxzero.loadModel` in a method that can take the Model | A parameter of the Model type |
| Take `Message` to read the payload, the sender or the time | The parameter for it |
| Put data of the feature in metadata | A field of the payload |

## Types

```java
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import jakarta.annotation.Nullable;
import java.time.Instant;
```

## More

Web handlers add the parts of a request (`@PathParam`, `@QueryParam`, the body); see `/docs/sdk/manuals/web`. An
`@HandleError` or `@HandleResult` method takes the message that led to it with `@Trigger`. An application can add
parameters of its own with a `ParameterResolver`; see its Javadoc.
