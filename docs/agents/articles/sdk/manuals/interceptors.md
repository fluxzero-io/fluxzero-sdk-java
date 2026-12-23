# Add behavior around every message

`io.fluxzero.sdk.publishing.DispatchInterceptor`, `io.fluxzero.sdk.tracking.handling.HandlerInterceptor`

## Purpose

Some behavior belongs to every message and not to one handler: a metadata value on everything that is sent, the
time that each handler takes, a check before anything leaves the application. Written into every handler it is
forgotten in one of them. An interceptor adds it in one place: a dispatch interceptor around every message that
is sent, a handler interceptor around every handler that runs.

## Add something to every sent message

```java
public class ChannelInterceptor implements DispatchInterceptor {
    @Override
    public Message interceptDispatch(Message message, MessageType type, String topic) {
        return message.getMetadata().containsKey("channel")
                ? message : message.addMetadata("channel", "web-shop");
    }
}
```

The interceptor sees every command, query, event, metric and other message that the application sends,
including the events that a Model stores. A handler reads the value with a `Metadata` parameter.

| The dispatch interceptor | What happens |
| --- | --- |
| Returns the message | It is sent as it is |
| Returns a changed message | The changed message is sent |
| Returns `null` | Nothing is sent and the sender gets no error; a sender that waits gets `null` |
| Throws an exception | Nothing is sent and the sender gets the exception |

## Measure every handler

```java
public class Timing implements HandlerInterceptor {
    @Override
    public Function<DeserializingMessage, Object> interceptHandling(
            Function<DeserializingMessage, Object> next, HandlerInvoker invoker) {
        return message -> {
            long start = System.nanoTime();
            try {
                return next.apply(message);
            } finally {
                record(invoker.getTargetClass(), System.nanoTime() - start);
            }
        };
    }
}
```

`next.apply(message)` runs the handler. Not calling it skips the handler: what the interceptor returns is then the
result. An exception from the interceptor reaches the sender like an exception from the handler.

## Register

| Scope | How |
| --- | --- |
| The whole application, with Spring | A `FluxzeroCustomizer` bean: `builder -> builder.addDispatchInterceptor(new ChannelInterceptor())` |
| The whole application, without code | The class name in `META-INF/services/io.fluxzero.sdk.publishing.DispatchInterceptor` |
| The handlers of one consumer | `@Consumer(name = "shipping-mails", handlerInterceptors = Timing.class)` |
| Only some kinds of messages | `addDispatchInterceptor(interceptor, MessageType.COMMAND)` |
| A test | `TestFixture.create(DefaultFluxzero.builder().addDispatchInterceptor(new ChannelInterceptor()), handlers)` |

`addHandlerInterceptor` and `addBatchInterceptor` work the same. A batch interceptor wraps every batch that a
consumer handles, for a resource that lives as long as the batch.

## Edge cases

- **`null` is silent.** A command that a dispatch interceptor drops is not handled, and its sender cannot tell.
  Throw an exception when the sender must know.
- **Model commands.** A handler interceptor also wraps the handling of a command by a Model, not only the
  handler classes.
- **An interceptor of a consumer** only runs for handlers that get their messages through that consumer, in both
  fixtures. A batch interceptor only runs in `TestFixture.createAsync`, where it wraps one batch of the consumer.
- **A service file applies to every test.** An interceptor registered in `META-INF/services` also runs in every
  `TestFixture` of the project.
- **The order** of several interceptors follows `@Order` of Fluxzero or of Spring: a lower value runs first,
  an interceptor without `@Order` counts as 0, and equal values run in the order of registration.

## Do not

| Do not | Use instead |
| --- | --- |
| Check roles or users in an interceptor | `@RequiresUser`, `@RequiresRole`; see `/docs/sdk/manuals/authorization` |
| Put business rules in an interceptor | `@AssertLegal` or the handler |
| Drop a message by returning `null` when the sender must know | An exception |
| Catch and hide the exception of `next.apply` | Let it pass, so the failure is handled |
| Put a user or a protected value in metadata | `Message.addUser`; `@ProtectData` |
| Add timing or logging to every handler by hand | A handler interceptor |

## Types

```java
import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.spring.FluxzeroCustomizer;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import java.util.function.Function;
```

## More

The three boundaries, serialized messages and trace metadata are in `/docs/sdk/extensions/interceptors`.
