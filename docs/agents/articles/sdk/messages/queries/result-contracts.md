Use this when a query can return no matching value or when a fixture result assertion is unclear. The generic argument of `Request<R>` is the unwrapped public result contract.

## Generic results

For `Request<Batch<Item>>`, the default Jackson gateway can recover the element type if an external reply
carries only the raw name of `Batch`. The hint must supply concrete classes for unbounded parameters. An explicit type on
the wire, a different concrete subclass, or a custom serializer retains its own decoding behavior.
Exercise generic responses with `TestFixture.createAsync` because local handling can bypass serialization.

## Declare the value type, not `Optional`

For a query whose successful value is `AssetJob`, declare `Request<AssetJob>`. A handler may return `AssetJob`, `null`, or `Optional<AssetJob>`; Fluxzero validates the handler's unwrapped type against `AssetJob` and unwraps `Optional.empty()` to a `null` result.

The direct nullable form is:

```java
public record GetAssetJob(AssetJobId assetJobId) implements Request<AssetJob> {
    @HandleQuery
    AssetJob handle() {
        return Fluxzero.<AssetJob>loadModel(assetJobId).orElse(null);
    }
}
```

The equivalent optional-producing handler still declares `Request<AssetJob>`:

```java
public record FindAssetJob(AssetJobId assetJobId) implements Request<AssetJob> {
    @HandleQuery
    Optional<AssetJob> handle() {
        return Optional.ofNullable(Fluxzero.<AssetJob>loadModel(assetJobId).get());
    }
}
```

For a typed request, the SDK resolves one asynchronous wrapper (`CompletionStage` or `Future`) and then one
optional wrapper before comparing the result with `Request<R>`. For example, a handler can return
`CompletableFuture<Optional<AssetJob>>` for `Request<AssetJob>`. Both local handling and result publication
deliver the value or `null`. Prefer a completion stage to a plain future, which needs a waiting virtual thread
while pending.

Assert present and absent normal outcomes as:

```java
fixture.whenQuery(new GetAssetJob(existingId))
        .expectResult(AssetJob.class);

fixture.whenQuery(new GetAssetJob(missingId))
        .expectNoResult();
```

`expectNoResult()` means the unwrapped handler result is `null`. It does not mean an empty collection or an exception.

## Reject a wrapped request contract

Do not put `Optional` in the request generic:

```java
public record FindAssetJob(AssetJobId assetJobId) implements Request<Optional<AssetJob>> {
    @HandleQuery
    Optional<AssetJob> handle() {                  // invalid request contract
        return Optional.ofNullable(Fluxzero.<AssetJob>loadModel(assetJobId).get());
    }
}
```

Fluxzero unwraps the handler return to `AssetJob` and then compares it with the declared `Optional<AssetJob>`, so this contract is rejected. `Request<Optional<AssetJob>>` with a handler returning `AssetJob` is invalid for the same reason. Do not weaken annotation processing to make either mixed form compile.

The annotation-processor diagnostic may say `Return type of request handler is invalid. Should be
java.util.Optional<...>`. In this situation, do not mechanically change the handler to return another nested
`Optional`. Inspect the request declaration first: it usually means `Request<Optional<R>>` made the declared result
contract optional while the handler's return was unwrapped to `R`. Declare `Request<R>` and keep `Optional<R>` only as
the handler implementation's normal absence mechanism.

Keep the unwrapped value type consistent across self-handling and standalone handlers, `Fluxzero.queryAndWait(...)`, fixture assertions, and endpoint response mapping. A handler exception is an exceptional result and belongs under `expectExceptionalResult(...)`; it is not an absent normal value.

These examples assume `@Model` state. For existing persisted Models, keep their Model loading API until a
deliberate migration. Use `Fluxzero.loadGraph(...)` when the query needs lazy relationships, not only the model value.
