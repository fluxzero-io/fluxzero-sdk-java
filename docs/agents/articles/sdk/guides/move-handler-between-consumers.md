# Move a handler to another consumer

This guide shows how to move a handler from one consumer to another without missing a message. Use it when:

- one handler of a shared consumer needs a consumer of its own, for example because it is slow;
- two consumers must become one;
- a handler must handle the past again while it also goes on with new messages.

A consumer remembers how far it is in the log. A handler that simply gets another `@Consumer` name starts in a
new consumer at the end of the log, and what the old consumer had not handled yet is missed. So the move is
done at a fixed index: the old consumer handles everything before it, the new consumer everything from it.

For the time of the move the consumers are set on the builder, not with `@Consumer`, because the handler belongs
to both for a while. Take `@Consumer` off the handler classes involved.

## 1. Choose the index

```java
long cutover = IndexUtils.indexFromTimestamp(Instant.parse("2027-01-15T03:00:00Z"));
```

Take a moment in the future and write it down as a constant. Every instance of the application must use the same
value, so do not compute it from the current time.

## 2. Split: give one handler a consumer of its own

`OrderIndex` and `CustomerIndex` share the consumer `orders`. `CustomerIndex` moves to `customer-index`.

```java
@Bean
FluxzeroCustomizer consumers() {
    return builder -> builder
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("customer-index")
                    .handlerFilter(handler -> handler instanceof CustomerIndex)
                    .minIndex(cutover)
                    .exclusiveBeforeMinIndex(false)
                    .build(), MessageType.EVENT)
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("orders")
                    .handlerFilter(handler -> handler instanceof OrderIndex || handler instanceof CustomerIndex)
                    .build(), MessageType.EVENT);
}
```

- `CustomerIndex` gets the events before `cutover` in `orders` and the events from `cutover` in `customer-index`.
- **The new consumer comes first.** With `orders` first, `orders` keeps the handler and nothing moves.
- **`exclusiveBeforeMinIndex(false)` is needed.** Without it the new consumer owns the handler for the whole log,
  and the events before `cutover` are never handled by it.
- `orders` keeps its name, so it keeps its position. `customer-index` is a name that was not used before.

## 3. Merge: bring two handlers into one consumer

`OrderIndex` runs in `order-index` and `CustomerIndex` in `customer-index`. Both move to `indexes`.

```java
builder.addConsumerConfiguration(ConsumerConfiguration.builder()
                .name("order-index")
                .handlerFilter(handler -> handler instanceof OrderIndex)
                .maxIndexExclusive(cutover)
                .exclusiveAfterMaxIndex(false)
                .build(), MessageType.EVENT)
        .addConsumerConfiguration(ConsumerConfiguration.builder()
                .name("customer-index")
                .handlerFilter(handler -> handler instanceof CustomerIndex)
                .maxIndexExclusive(cutover)
                .exclusiveAfterMaxIndex(false)
                .build(), MessageType.EVENT)
        .addConsumerConfiguration(ConsumerConfiguration.builder()
                .name("indexes")
                .handlerFilter(handler -> handler instanceof OrderIndex || handler instanceof CustomerIndex)
                .minIndex(cutover)
                .exclusiveBeforeMinIndex(false)
                .build(), MessageType.EVENT);
```

Each old consumer goes on from its own position up to `cutover`, and `indexes` starts at `cutover`. Without
`exclusiveAfterMaxIndex(false)` the old consumers keep the handlers, and the events from `cutover` are not handled
at all.

## 4. Roll out, and clean up later

1. Deploy the application with these consumers before the moment of `cutover`. Stop every instance with the old
   setup first: old and new instances must not run together.
2. Leave the setup in place until the old consumers have handled everything before `cutover`.
3. Then take the old part away: after a split remove `CustomerIndex` from the filter of `orders`, and after a
   merge remove the two old consumers. The handler classes can get a plain `@Consumer` again.

If the moment has passed before every old instance was stopped, choose a later moment.

## Handle the past again while new messages go on

To fill a view again while the handler goes on with new events, give the handler a second consumer that starts
at the beginning and is not exclusive:

```java
builder.addConsumerConfiguration(ConsumerConfiguration.builder()
        .name("customer-rebuild")
        .handlerFilter(handler -> handler instanceof CustomerIndex)
        .minIndex(0L)
        .exclusive(false)
        .build(), MessageType.EVENT);
```

The handler now gets every event twice: once in its own consumer and once in `customer-rebuild`. Without
`exclusive(false)` the first consumer that names the handler is the only one that gets it. Use this only for a
handler whose effect may happen twice, such as one that stores a document under its ID.

## Test it

The asynchronous fixture runs the consumers of a builder: `TestFixture.createAsync(builder, handlers)`. An index
comes from the time of the fixture, so publish an event, move the time past the moment of `cutover` with
`givenElapsedTime`, and publish another. The synchronous fixture has no consumers and shows nothing of this.

## See also

- `/docs/sdk/manuals/consumers`: consumers in general.
- The Javadoc of `ConsumerConfiguration`: every setting.
