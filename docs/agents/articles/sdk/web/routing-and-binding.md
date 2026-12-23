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

Name injected parameters explicitly when the route or public contract depends on a different name. Java annotation processing records method parameter metadata, but an explicit `@PathParam("articleId")` or `@QueryParam("offset")` keeps the binding and OpenAPI intent visible.

Path parameters are percent-decoded once as UTF-8 after raw-path route matching and before type conversion.
Literal `+` stays `+`; `%2F` is part of the parameter value, not a route separator. Do not decode injected values again.

A `String`, `byte[]` (`ByteArray` in Kotlin) or `InputStream` body parameter receives the HTTP body exactly as sent,
whatever its content type. Use one of these to verify a signature over the body, then parse the verified text. JSON is not decoded: whitespace and
duplicate keys remain, and the JSON string `"hello"` keeps its quotes. Use `JsonNode` or a DTO for decoded values.
An empty `application/json` body gives `null`. `WebRequest.getPayloadAs(String.class)` and `getPayloadAs(byte[].class)`
also give the original body, but call one of them once: a large body can arrive as a stream. With a `WebRequest`
parameter, malformed `application/json` returns HTTP 400 before the handler runs.

With default binding, a zero-byte HTTP body gives a DTO parameter the value `null` for `application/json`,
including parameters such as `charset=utf-8`, and for media types ending in `+json`.
A nonempty body containing only spaces, tabs or line breaks returns HTTP 400. Whitespace around a JSON value is allowed.
Put role requirements on the handler if they must also apply when there is no DTO to authorize.

For a selected route, malformed JSON or a value that cannot be read as the body DTO (for example an invalid date) produces HTTP 400 without invoking the endpoint. This also applies when a `UserProvider` is registered: body conversion is not a reason to discard a matching route. The default response contains a safe request-format message; the original deserialization cause remains available internally. Verify raw invalid bodies through routed HTTP tests, including asynchronous tracking, rather than calling the handler directly.

## Verify runtime and generated paths together

For each static route added or changed:

1. Call the exact expected URL through `TestFixture`.
2. Use values that expose swapped or missing path/query parameters.
3. Parse served OpenAPI and assert the same exact path, method, and parameter names.
4. Exercise literal routes beside dynamic siblings.
5. If a child path deliberately resets a package prefix, add a test that would fail if the inherited prefix were appended.

For a dynamic property-derived path, drive the actual handler instance through the runtime router and assert the resolved value; do not require a build-time OpenAPI path that cannot be known statically.

A generated path alone does not prove runtime binding, and a direct method call proves neither routing nor OpenAPI. Read routed HTTP endpoint testing and generated API discovery for the two complementary matrices.
