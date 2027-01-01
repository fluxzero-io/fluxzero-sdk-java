Use this when package, class, and handler routes must compose, or when an endpoint binds path, query, header, cookie, or body values.

## Compose `@Path` deliberately

Fluxzero inspects `@Path` from outer packages through the concrete package, handler class, annotated properties, and handler method. Relative values append; an `@Path` value beginning with `/` or containing an absolute URL resets everything before it.

| Declaration | Effective base or route |
| --- | --- |
| package `@Path("/api")`, class `@Path("articles")` | `/api/articles` |
| package `@Path("/api")`, class `@Path("/articles")` | `/articles` |
| package `@Path("/api")`, class `@Path("articles")`, method `@Path("admin")` | `/api/articles/admin` |
| same hierarchy with method `@Path("/admin")` | `/admin` |
| package `@Path("/api")`, class `@Path("articles")`, `@HandleGet("/counts")` | `/api/articles/counts` |

Use one absolute root and relative nested `@Path` segments when you want composition:

```java
// package-info.java
@Path("/api")
package com.example.app.web;

import io.fluxzero.sdk.web.Path;
```

```java
@Component
@Path("articles")
final class KnowledgeEndpoint {
    @HandleGet("/{articleId}")
    ArticleView get(@PathParam("articleId") ArticleId articleId) {
        return Fluxzero.queryAndWait(new GetArticle(articleId));
    }
}
```

The reset rule above applies to nested `@Path` annotations. A leading slash in `@HandleGet`, `@HandlePost`, or another `@Handle*` mapping is not the same as a leading slash in `@Path`: the mapping is normalized and appended to the computed handler base. An absolute URL mapping can deliberately replace that base. Use an intentional absolute child `@Path` only when replacing the inherited prefix is the contract.

An instance/property-derived `@Path` is evaluated at runtime. Generated OpenAPI can compose static package, type, and method path values, but it cannot enumerate arbitrary runtime property values. Prefer static paths for discoverable application APIs; otherwise document and test the dynamic route separately instead of claiming the generated artifact contains every runtime value.

Without `@Path` or a mapping value, `@HandleGet` serves `/`. An empty request URL also denotes that root;
non-root routes still require their declared path. Automatic HEAD/OPTIONS use the same root route.

## Put transport annotations on handler parameters

`@PathParam`, `@QueryParam`, `@HeaderParam`, `@CookieParam`, `@FormParam`, and `@BodyParam` target handler method parameters. They do not belong on request-record components. `@WebParam` is the meta-annotation used to define parameter annotations; do not place it directly on an endpoint parameter or DTO field:

```java
@HandleGet
ArticlePage find(
        @QueryParam("term") String term,
        @QueryParam("offset") @PositiveOrZero int offset,
        @QueryParam("limit") @Min(1) @Max(100) int limit) {
    return Fluxzero.queryAndWait(new FindArticles(term, offset, limit));
}

@HandlePost
ArticleId add(@Valid PublishArticleRequest request) {
    // map the body DTO to a command
}

record PublishArticleRequest(
        @ApiDoc(required = true) @NotBlank String articleId,
        @ApiDoc(required = true) @NotBlank String title) {
}
```

Use a plain request DTO parameter for the whole JSON body. Use `@BodyParam` on method parameters only when deliberately extracting named body fields. Put Jakarta validation and `@ApiDoc(required = true)` on DTO record components according to the runtime and generated contract; do not put web injection annotations there.

Missing JSON body fields and explicit JSON nulls provide no parameter value. When using
`WebRequestContext.getParameter(name, sources...)`, resolution continues to the next configured source.
The same rule applies in Java and Kotlin. `ReflectionUtils.hasProperty` distinguishes an absent JSON field
(`false`) from a present field with a null value (`true`); `readProperty` returns an empty optional for both.

An absent parameter is `null`. A primitive parameter (`int`, `boolean`, Kotlin `Int`) is required: when it is missing, or when any parameter value cannot be converted to its declared type, the resolver throws a `ValidationException` such as `The query parameter 'offset' is required.` or `... is invalid.`, which the default mapper answers with 400. Use a wrapper or nullable type for optional parameters.

Type arguments are honored: `@BodyParam("present") Set<UserId>` contains `UserId` objects. A collection with an element type, or an array such as `UserId[]`, receives every value of a repeated query parameter, header, or form field. A blank text in a collection may become `null`. Malformed JSON for a `@BodyParam` and a malformed part or encoded value in a form give a `DeserializationException`, answered with 400 as for a request DTO. A multipart body without its boundary is read as an empty form. A type variable of a generic handler base class, as in `List<T>`, is not resolved: declare the concrete type.

Name injected parameters explicitly when the route or public contract depends on a different name. Java annotation processing records method parameter metadata, but an explicit `@PathParam("articleId")` or `@QueryParam("offset")` keeps the binding and OpenAPI intent visible.

The same method-parameter boundary applies in Kotlin:

```kotlin
@Component
@Path("/api/folios")
class FolioEndpoint {
    @HandleGet("/{folioId}")
    fun get(@PathParam("folioId") folioId: String): FolioView =
        Fluxzero.queryAndWait(GetFolio(folioId))

    @HandlePost
    fun register(@Valid request: RegisterFolioRequest): String =
        Fluxzero.sendCommandAndWait(RegisterFolio(request.folioId, request.caption))
}

data class RegisterFolioRequest(
    @field:NotBlank val folioId: String,
    @field:NotBlank val caption: String
)
```

A `String`, `byte[]` (`ByteArray` in Kotlin) or `InputStream` body parameter receives the HTTP body exactly as sent,
whatever its content type. Use one of these to verify a signature over the body, then parse the verified text. JSON is not decoded: whitespace and
duplicate keys remain, and the JSON string `"hello"` keeps its quotes. Use `JsonNode` or a DTO for decoded values.
An empty `application/json` body gives `null`. `WebRequest.getPayloadAs(String.class)` and `getPayloadAs(byte[].class)`
also give the original body, but call one of them once: a large body can arrive as a stream. With a `WebRequest`
parameter, malformed `application/json` returns HTTP 400 before the handler runs.
Send the original JSON in tests with `WebRequest.Builder.rawJson(...)`.

With default binding, a zero-byte HTTP body gives a DTO parameter the value `null` for `application/json`,
including parameters such as `charset=utf-8`, and for media types ending in `+json`.
A nonempty body containing only spaces, tabs or line breaks returns HTTP 400. Whitespace around a JSON value is allowed.
`STRICT` requires a JSON value, so an absent body returns HTTP 400 while an explicit JSON `null` passes
the syntax check. `EXACT` rejects both.
Put role requirements on the handler if they must also apply when there is no DTO to authorize.

For a selected route, malformed JSON or a value that cannot be read as the body DTO (for example an invalid date) produces HTTP 400 without invoking the endpoint. This also applies when a `UserProvider` is registered: body conversion is not a reason to discard a matching route. The default response contains a safe request-format message; the original deserialization cause remains available internally. Verify raw invalid bodies through routed HTTP tests, including asynchronous tracking, rather than calling the handler directly.

The request is a whole-body DTO, so its properties have validation annotations, not `@BodyParam`/`@QueryParam`.
Use Kotlin annotation use-site targets such as `@field:NotBlank` to make DTO validation unambiguous, and enable kapt
as described by Kotlin setup for generated API discovery. Test the exact route and decoded response through the
fixture; direct Kotlin method calls bypass web binding just as Java calls do.

Path parameters are percent-decoded once as UTF-8 after raw-path route matching and before type conversion.
Literal `+` stays `+`; `%2F` is part of the parameter value, not a route separator. Do not decode injected values again.

## Verify runtime and generated paths together

For each static route added or changed:

1. Call the exact expected URL through `TestFixture`.
2. Use values that expose swapped or missing path/query parameters.
3. Parse served OpenAPI and assert the same exact path, method, and parameter names.
4. Exercise literal routes beside dynamic siblings.
5. If a child path deliberately resets a package prefix, add a test that would fail if the inherited prefix were appended.

For a dynamic property-derived path, drive the actual handler instance through the runtime router and assert the resolved value; do not require a build-time OpenAPI path that cannot be known statically.

A generated path alone does not prove runtime binding, and a direct method call proves neither routing nor OpenAPI. Read routed HTTP endpoint testing and generated API discovery for the two complementary matrices.

## Strict typed JSON bodies

Use `bodyBinding = BodyBinding.STRICT` on `@HandleWeb` or a specialized HTTP or WebSocket annotation to reject
duplicate keys (including nested keys) and trailing JSON values before binding. The default response mapper
returns HTTP 400. The configured serializer still controls type conversions. Raw bodies, forms and non-JSON
formats keep their existing behavior.

`BodyBinding.DEFAULT` uses normal binding unless `strictBody = true`, which selects `STRICT`.
An explicit `STRICT` or `EXACT` applies regardless of `strictBody`. When using `bodyBinding`, all routes
on a method must agree on the effective binding or registration fails.

Use `bodyBinding = BodyBinding.EXACT` for a typed whole JSON body when the original token type matters.
This includes syntax checks, rejects unknown nested fields and integer coercion (including `2.0` and `2e0`),
and preserves string whitespace. Send UTF-8 JSON with `application/json` or a `+json` media type.
For Java record components use `@JsonSetter(nulls = Nulls.FAIL)` to reject explicit null and
`@JsonProperty(required = true)` to require presence. Kotlin constructor nullability needs the Jackson Kotlin
module. Kotlin reflection checks element nullability at each level of constructor and whole body collections.
Unknown fields still fail when a DTO class or property declares `@JsonIgnoreProperties(ignoreUnknown = true)`.
A root JSON null is invalid even for `Optional` or `JsonNode`. Exactly one argument must use
the web payload resolver. Injected parameters such as `WebRequest`, `@PathParam` and `User` may accompany it.
A required Java reference may still be null. Explicit `@JsonDeserialize(using = ...)` and
`contentUsing` readers control token acceptance and conversion. Constructors may normalize values.
Use either a property's primary name or one of its Jackson aliases, at most once per object.
Send URI and UUID values as strings. Use lowercase canonical UUID map keys and finite numeric keys
that round-trip to their original string.
Floating-point rounding is allowed, but overflow and underflow to zero fail. Use ISO-8601 strings for
`Instant`. Other module-defined types follow their Jackson deserializers. Jakarta Validation sees only
successfully bound DTOs.

`maxBodyBytes` independently limits a whole body by actual bytes, including whitespace and socket envelopes.
Use one limit per handler method. A handler can take just a `WebRequest` and injected parameters such as
path variables, or named `@FormParam` fields (including `WebFormPart`). For forms the entire encoded body
counts, including multipart boundaries and part headers; oversized input fails before form binding.
For example, `@HandlePost(value = "/upload", maxBodyBytes = 1024)` can accompany
`@FormParam("file") @NotNull WebFormPart file`. Keep required-field validation. `EXACT` remains incompatible
with form parameters. The limit alone does not require JSON or a non-empty body. `EXACT` still needs a typed body.
The limit is checked before the media type. An absent body counts as zero bytes and explicit JSON `null` as four.
A JSON reply or explicitly typed binary `SocketResponse` with a pending request ID is exempt.
The default proxy sends untyped frames, so unrecognized binary frames remain bounded. The default limit is `-1` (disabled).
Keep proxy limits for transport buffering. The default mapper returns HTTP 413 for
`WebBodyTooLargeException` and HTTP 400 for other binding failures. A custom mapper can override either status.
Document the lexical and size requirements alongside the generated OpenAPI schema. For both fixture modes use
`WebRequest.post("/changes").rawJson(json).build()` with a string or byte array. Ordinary JSON serialization
may encode a byte array as Base64. A prebuilt object cannot prove lexical or byte constraints.
