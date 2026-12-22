# External HTTP stubs and consumers

An absolute `@HandleGet` or `@HandlePost` handler in TestFixture is an ordinary WEBREQUEST handler. Its URL
selects a route; it does not classify a handler as a remote service or give it a separate consumer.

If an application endpoint waits for an external HTTP response, give its test stub a separate explicit consumer.
Keep the application's configured consumers unchanged. Otherwise `perPackage` can put a same-package endpoint
and stub on one consumer. Both fixtures report that deadlock when the endpoint waits with a blocking send such as
`sendAndWait`: the synchronous fixture as a potential production deadlock, the async fixture as a consumer deadlock,
at the moment the handler sends the request. The async fixture really uses tracking, so a handler that blocks in
another way, for example on the future of `send(...)`, still waits for work the occupied consumer cannot execute.

```java
class AppEndpoint {
    @HandleGet("/app")
    WebResponse handle() {
        return Fluxzero.get().webRequestGateway()
                .sendAndWait(WebRequest.get("https://api.example.com/check").build());
    }
}

@Consumer(name = "external-api-stub")
class ExternalApiStub {
    @HandleGet("https://api.example.com/check")
    WebResponse handle() {
        return WebResponse.builder().status(204).build();
    }
}

@Test
void callsExternalApi() {
    TestFixture.create(new AppEndpoint(), new ExternalApiStub())
            .whenGet("/app")
            .expectWebResult(response -> response.getStatus() == 204)
            .expectNoErrors();
}
```

```kotlin
class AppEndpoint {
    @HandleGet("/app")
    fun handle(): WebResponse = Fluxzero.get().webRequestGateway()
        .sendAndWait(WebRequest.get("https://api.example.com/check").build())
}

@Consumer(name = "external-api-stub")
class ExternalApiStub {
    @HandleGet("https://api.example.com/check")
    fun handle(): WebResponse = WebResponse.builder().status(204).build()
}

@Test
fun callsExternalApi() {
    TestFixture.create(AppEndpoint(), ExternalApiStub())
        .whenGet("/app")
        .expectWebResult { it.status == 204 }
        .expectNoErrors()
}
```

Repeat with `createAsync` when consumer/tracking behavior is relevant. A builder-level
`ConsumerConfiguration` with an exact handler filter is the alternative when the stub cannot be annotated.
Use unique names for different configurations. A same-name conflict reports the registration's handler types
without inspecting their instance values or rerunning custom filters; that list is context, not a claim that
every listed type belongs to both conflicting configurations.

## Handlers from test sources

With `fluxzero.test.isolateTestHandlers` (`FLUXZERO_TEST_ISOLATE_TEST_HANDLERS`) enabled, the default from
`fluxzero.defaults.version` 2026.12.22, a handler class from test sources that has no `@Consumer` and no matching
`ConsumerConfiguration` gets a default consumer apart from the application's handlers. Its name is the usual
default name with a `test_` prefix. A stub in the package of the waiting endpoint then needs no annotation.

- This holds for every message type: a command or query handler that only exists in the test as well.
- A class is a test class when it is loaded from a directory of compiled test classes: Maven `test-classes`, a
  Gradle source set whose name contains `test`, or an IDE's `out/test` or `bin/test`. A class from a jar is not.
- Two test handlers that wait for each other still share a consumer. Give one an explicit consumer.
- Explicit consumers are never changed. The property is read when the fixture is created.

## Defaults and registration

`fluxzero.tracking.unconfiguredHandlerConsumerMode`
(`FLUXZERO_TRACKING_UNCONFIGURED_HANDLER_CONSUMER_MODE`) explicitly selects the fallback; otherwise
`fluxzero.defaults.version` chooses it:

| Defaults version | Fallback for unconfigured handlers |
| --- | --- |
| Missing or before 2026.05.20 | `defaultAppConsumer`: shared application consumer |
| 2026.05.20 through 2026.07.26 | `perHandler`: one per handler class |
| 2026.07.27 or newer | `perPackage`: one per exact package and message type |

Explicit `@Consumer` and matching custom configurations retain their normal precedence. Do not change only
fixture defaults to hide a topology problem. Two handlers sharing a consumer must use compatible identical
configuration; additional handlers can be registered after tracking starts, but that does not rewind its position.
Registration is not a live reconfiguration API. Register stubs before sending requests that need them.

Namespaces and authorization/interceptors still apply to stubs. Configure the stub in the namespace used by the
outgoing gateway and test both allowed and denied callers. `...ByUser` supplies caller identity; it does not
prove real cookie/bearer authentication. Keep raw credential-establishment tests separate.
Configure a UserProvider that can resolve the supplied test identity; `addUser` metadata alone does not authenticate
a real remote HTTP server. Use that server's credential contract. In async HTTP tests a rejected downstream stub
can return an error WebResponse to the calling endpoint; the sync fixture may surface its exception directly.
Assert the boundary actually under test rather than assuming every downstream rejection fails the outer handler.

## Request identity

For absolute HTTP(S) requests, the fixture marks an implicit sender anonymous before dispatch authentication.
An employee who calls an application endpoint therefore grants no roles to its outgoing HTTP request.
The provider can still resolve credentials from headers. An explicit `request.addUser(user)` or a `...ByUser` call
on the request itself preserves the sender. An unresolved explicit identity still fails authentication.
Relative routes, WebSocket methods and other schemes retain their usual sender behavior.

## Request body

A handler of an absolute URL with any scheme (`https://`, `ws://`, a custom `scheme://`) receives the body as the
external service would, in synchronous and asynchronous fixtures: the payload as the application serialized it, without its Java type. This matches a
Fluxzero endpoint behind the proxy: `WebRequest.getPayload()` is a JSON tree when the request's `Content-Type` is
`application/json` and bytes otherwise; a typed body parameter is read from the JSON either way.

- Bind the body to a stub-owned type or `JsonNode`. Do not register a type alias to replace the application's request
  type; the stub never sees that type.
- Authorization and validation declared on the application's request type (for example a package-level
  `@RequiresAnyRole`) do not apply to the stub. A body parameter of that type applies them again, like a production
  endpoint would.
- Headers, method-level authorization and interceptors still apply.
- `expectWebRequests(...)` and `expectOnlyWebRequests(...)` still compare the request as the application published
  it, with the Java payload.
- Application routes (paths such as `/api/orders`) and bodies that are already bytes, text or a stream are delivered
  unchanged.

## What this test does not simulate

The fixture routes native-HTTP settings to registered handlers too. It preserves the retry count/status policy
without real retry delays; it does not test sockets, TLS, proxy behavior or remote transport envelopes.
`sendAndWait` only changes how the caller waits. It does not make a real request local. Use transport tests
for source/request-ID correlation and real HTTP tests for headers, body mapping and network failures.
