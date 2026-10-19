# Message Handling

In Fluxzero, every interaction—be it a domain command, a query, or a web request—is a message. This unified approach
eliminates infrastructure boilerplate and ensures your logic is consistent, testable, and scalable.

---

## Quick Navigation

- [Handling Messages](#handling-messages)
    - [@HandleCommand (Self-Handling & Standalone)](#handlecommand)
    - [@HandleQuery](#handlequery)
    - [Handling Events & Notifications](#events-notifications)
    - [Specialized Handlers](#specialized-handlers)
        - [@HandleSchedule](#handleschedule)
        - [@HandleCustom](#handlecustom)
        - [@HandleDocument](#handledocument)
        - [@HandleError](#handleerror)
        - [@HandleMetrics](#handlemetrics)
        - [@HandleResult / @HandleWebResponse](#results-responses)
    - [Routing Keys (Client-side Filtering)](#routing-keys)
    - [Handler Types (Tracking vs. Local)](#handler-types)
    - [Handler Parameters](#handler-parameters)
- [Defining Payloads (Commands & Queries)](#payloads)
- [Web & WebSocket Handling](#web-handling)
    - [@HandleGet / @HandlePost](#web-requests)
    - [HTTP Status Mapping](#http-mapping)
    - [Advanced Endpoint Patterns](#advanced-endpoints)
    - [@ServeStatic](#serve-static)
    - [WebSocket (@SocketEndpoint)](#websocket)
- [Handling Multiple Payloads](#multiple-payloads)
- [Handler Interceptors](#handler-interceptors)
- [Identifiers](#identifiers)
- [Common Pitfalls](#common-pitfalls)

---

## Handling Messages

### @HandleCommand

<a name="handlecommand"></a>

Used for messages that intend to change state.

**Example: Self-Handling Command (Interface Pattern)**

Recommended for updates to aggregates. Combined with `@TrackSelf` to ensure asynchronous tracking. The `@Consumer`
annotation creates an isolated named consumer, allowing this command type to be tracked and processed independently.

[//]: # (@formatter:off)
```kotlin
@TrackSelf
@Consumer(name = "user-update")
interface UserUpdate {
    @NotNull
    @RoutingKey
    fun userId(): UserId

    @HandleCommand
    fun handle(): UserProfile {
        return Fluxzero.loadAggregate(userId())
            .assertAndApply(this)
            .get()
    }
}
```
[//]: # (@formatter:on)

**Example: Creating, Updating, and Deleting Aggregates**

[//]: # (@formatter:off)
```kotlin
// 1. Create Aggregate
data class CreateProject(val projectId: ProjectId, @field:NotNull @field:Valid val details: ProjectDetails) : ProjectUpdate {
    @Apply
    fun apply(): Project {
        return Project(projectId = projectId, details = details)
    }
}

// 2. Update Aggregate
data class UpdateProjectDetails(val projectId: ProjectId, @field:NotNull @field:Valid val details: ProjectDetails) : ProjectUpdate {
    @Apply
    fun apply(project: Project): Project {
        return project.copy(details = details)
    }
}

// 3. Delete Aggregate
data class DeleteProject(val projectId: ProjectId) : ProjectUpdate {
    @Apply
    fun apply(project: Project): Project? {
        return null // Clears the aggregate value (but leaves the stored events)
    }
}
```
[//]: # (@formatter:on)

**Example: Creating, Updating, and Deleting Sub-Entities**

Sub-Entities can be added without modifying the parent aggregate directly. Fluxzero will take of updating the parent
aggregate's state automatically.

[//]: # (@formatter:off)
```kotlin
// 1. Create Sub-Entity (Task within Project)
data class CreateTask(val projectId: ProjectId, @field:NotNull val taskId: TaskId, @field:NotNull @field:Valid val details: TaskDetails) : ProjectUpdate {
    @Apply
    fun apply(): Task {
        return Task(taskId = taskId, details = details)
    }
}

// 2. Update Sub-Entity
data class UpdateTaskStatus(val projectId: ProjectId, @field:NotNull val taskId: TaskId, val completed: Boolean) : ProjectUpdate {
    @Apply
    fun apply(task: Task): Task {
        return task.copy(completed = completed)
    }
}

// 3. Delete Sub-Entity
data class RemoveTask(val projectId: ProjectId, @field:NotNull val taskId: TaskId) : ProjectUpdate {
    @Apply
    fun apply(task: Task): Task? {
        return null // Deletes the entity
    }
}
```
[//]: # (@formatter:on)

**Example: Standalone Command Handler**

Used for actions that don't directly target an aggregate's state (e.g., sending an external notification).

[//]: # (@formatter:off)
```kotlin
@Component
class EmailHandler {
    @HandleCommand
    fun handle(command: SendWelcomeEmail) {
        // Logic to trigger email via an external gateway
    }
}
```
[//]: # (@formatter:on)

### @HandleQuery

<a name="handlequery"></a>

Used for read-only requests. Usually self-handling. Queries MUST implement `Request<T>` to define the return type.

Prefer creating a dedicated query payload (with `@HandleQuery`) for data retrieval or computation instead of static utility methods. This keeps behavior explicit, reusable via messaging, and easy to test with `TestFixture`.

**Example: Full Query Implementation**

[//]: # (@formatter:off)
```kotlin
data class GetProjectDetails(@field:NotNull val projectId: ProjectId) : Request<Project> {
    @HandleQuery
    fun handleQuery(): Project {
        return Fluxzero.loadAggregate(projectId).get()
    }
}

// Usage:
val project = Fluxzero.query(GetProjectDetails(myId))
```
[//]: # (@formatter:on)

**Example: Self-Handling Query**

[//]: # (@formatter:off)
```kotlin
data class GetUserProfile(@field:NotNull val userId: UserId) : Request<UserProfile> {
    @HandleQuery
    fun handleQuery(): UserProfile {
        return Fluxzero.loadAggregate(userId).get()
    }
}
```
[//]: # (@formatter:on)

**Memoization**

For self-handling commands or queries, use `Fluxzero.memoize(...)` or `Fluxzero.memoizeIfAbsent(...)` for lightweight
runtime caching. Values are scoped to the current `Fluxzero` instance and, by default, to the calling class.

**Example: Standalone Query Handler**

Queries can also be handled in a separate component. Adding `@LocalHandler` ensures the query is handled synchronously
in the publication thread. Without `@LocalHandler`, a standalone handler defaults to **tracking** (asynchronous).

[//]: # (@formatter:off)
```kotlin
@Component
@LocalHandler
class UserQueryHandler {
    @HandleQuery
    fun handle(query: GetUserProfile): UserProfile {
        return Fluxzero.loadAggregate(query.userId).get()
    }
}
```
[//]: # (@formatter:on)

Use `@LocalOnly` sparingly on a payload or package when external publication would cross a security boundary. It invokes
local handlers only and suppresses `logMessage`; an unhandled request returns a failed future while an unhandled
non-request completes normally. Parent packages include child packages and `@LocalOnly(false)` restores normal fallback
for a more specific package or payload type.

> **Expired Requests**: `skipExpiredRequests` controls whether an indexed request may be skipped when its effective
> timeout already expired before handler invocation. Commands default to `false`; queries and HTTP web handlers default
> to `true`. Skipped requests publish `IgnoreMessageEvent` metrics instead of handler metrics.

**Advanced Tip (Rare): Incremental Identifiers**

If random IDs are not acceptable, implement incremental ID allocation as a dedicated query backed by persisted counter
state. For the full consumer-pattern details, see [Tracking: Incremental Identifiers](tracking.md#incremental-identifiers).

<a name="events-notifications"></a>

### Handling Events & Notifications

Events are handled asynchronously. Usually the flow is: `Command -> @Apply -> Event payload`, or when an event is
published explicitly via `Fluxzero.publishEvent(...)`.

#### @HandleEvent

Used for side effects like sending emails or updating secondary projections within a specific context.

[//]: # (@formatter:off)
```kotlin
@Component
class AnalyticsHandler {
    @HandleEvent
    fun handle(event: CreateOrder) {
        // Asynchronous logic
    }
}
```
[//]: # (@formatter:on)

#### @HandleNotification

Enables handling ALL events of a filtered type across all message segments. This is often used for global statistics
collection or broadcasting updates over WebSockets.

[//]: # (@formatter:off)
```kotlin
@Component
class GlobalStatsHandler {
    @HandleNotification
    fun handle(event: CompletePayment) {
        // Collect statistics globally
    }
}
```
[//]: # (@formatter:on)

<a name="specialized-handlers"></a>

### Specialized Handlers

Fluxzero supports handling a variety of specialized message types.

#### @HandleSchedule

Used to handle scheduled messages (unless you are scheduling a command, which is handled via `@HandleCommand`).

[//]: # (@formatter:off)
```kotlin
@HandleSchedule
fun onSchedule(schedule: TerminateAccount) {
    // Logic to execute when the schedule triggers
}
```
[//]: # (@formatter:on)

#### @HandleCustom

Used to subscribe to custom topics.

[//]: # (@formatter:off)
```kotlin
@HandleCustom("my-topic")
fun onCustomMessage(payload: MyCustomPayload) {
    // Handle messages from the specified topic
}
```
[//]: # (@formatter:on)

#### @HandleDocument

Handles updates to specific document types. This handler receives a notification whenever a document has been added or
modified in the search index.

> **Nuance**: There is no guarantee that every intermediate update is received; the handler will always receive the last
> known state of the document.

For information on how to retroactively update a collection of documents, see
the [Retroactive Updates](#retroactive-updates) section in this manual.

[//]: # (@formatter:off)
```kotlin
@HandleDocument
fun onOrderDocument(document: OrderDocument) {
    // Handle document-related changes
}
```
[//]: # (@formatter:on)

When no argument is supplied, Fluxzero infers the collection from the first handler parameter. If the parameter type is
annotated with `@Searchable(collection = "...")`, that collection is used; otherwise the type's simple class name is
used. Use `@HandleDocument(documentClass = OrderDocument::class)` when the document type cannot be inferred from the
first parameter, and `@HandleDocument("orders")` when binding directly to a collection name.

### Retroactive Updates

If you need to retroactively update a collection of documents or handle errors in historical data, you can use the
Replay mechanism. See [Tracking: Replays](tracking.md#replays) for more details.

#### @HandleError

Used for error monitoring or handling.

`@HandleError` can be used to retroactively update earlier handler errors, acting similarly to a dead-letter queue (DLQ)
when needed. By using the `@Trigger` annotation on a parameter, you can inject the original payload that failed. For
more details, see the [Error Correcting](tracking.md#error-correcting) chapter.

When testing `@HandleError` behavior, use an asynchronous fixture:
`TestFixture.createAsync(...)`.

[//]: # (@formatter:off)
```kotlin
@HandleError
fun onError(error: Throwable, @Trigger failedCommand: CreateOrder) {
    // Handle domain or system errors
    // failedCommand contains the original payload that caused the error
}
```
[//]: # (@formatter:on)

<a name="handlemetrics"></a>

#### @HandleMetrics

Used for monitoring metrics of all applications in a Fluxzero cluster.
For built-in metric payloads such as `HandleMessageEvent`, `CompleteMessageEvent`, and `IgnoreMessageEvent`, see the
[Metrics](metrics.md) manual.

[//]: # (@formatter:off)
```kotlin
@HandleMetrics
fun onMetrics(metrics: HostMetrics) {
    // Collect or process system metrics
}
```
[//]: # (@formatter:on)

<a name="results-responses"></a>

#### @HandleResult & @HandleWebResponse

Used to handle the outcomes of asynchronous requests. Very rarely used directly.

[//]: # (@formatter:off)
```kotlin
@HandleResult
fun onResult(result: CommandResult) {
    // Handle the result of a previously sent command
}

@HandleWebResponse
fun onWebResponse(response: WebResponse) {
    // Handle the response from an external web request
}
```
[//]: # (@formatter:on)

<a name="handler-types"></a>

### Handler Types (Tracking vs. Local)

The following table summarizes how handlers are categorized and configured:

| Type                            | Pattern                                 | Configuration                                       |
|:--------------------------------|:----------------------------------------|:----------------------------------------------------|
| **Tracking** (Async/Persistent) | **Standalone**: `@Component`            | Use `@Consumer` to configure threads, retries, etc. |
|                                 | **Self-Handling**: `@TrackSelf`         | Isolated via `@Consumer`.                           |
|                                 | **Stateful**: `@Stateful`               | For sagas and long-running processes.               |
| **Local** (Sync/In-thread)      | **Standalone**: `@LocalHandler`         | Handled in the publication thread.                  |
|                                 | **Self-Handling**: Plain `@HandleQuery` | Optionally add `@LocalHandler` for settings.        |

### Handler Parameters

Handlers can inject various context parameters:

- **Payload**: The message object itself.
- **Sender**: The user/system that sent the message. User context MUST be injected via `Sender`; command/query payloads
  MUST NOT contain user IDs.
- **Metadata**: Key-value pairs attached to the message.
- **Instant**: The message timestamp.
- **Entity<T> or T**: The current state of the entity. In `@HandleEvent`, the entity is automatically played back to
  reflect its state immediately after the event occurred.
- **Entity<T> for optional state**: Use `Entity<T>` when the entity may not exist yet. In that case the injected wrapper
  is present but its value is empty. Useful for upsert-style handlers and idempotent startup/replay flows.
- **WebRequest / WebResponse / Schedule**: These extend `Message` and can be injected directly into handler methods when
  transport/scheduling metadata is needed.
- **@Autowired**: Standard Spring beans.

---

<a name="payloads"></a>

## Defining Payloads (Commands & Queries)

Payloads are typically implemented as immutable `data classes`. This is where you define the data required for an
operation and the constraints that must be met.

### Validation & Security

Fluxzero integrates with Jakarta Validation. Additionally, security annotations are checked **before** the message
reaches any handler.

[//]: # (@formatter:off)
```kotlin
@RequiresRole(Role.admin)
data class CreateProject(
    @field:NotNull val projectId: ProjectId,
    @field:Valid val details: ProjectDetails
) : ProjectUpdate, Request<ProjectId>
```
[//]: # (@formatter:on)

---

<a name="web-handling"></a>

## Web & WebSocket Handling

### Web Requests

<a name="web-requests"></a>

Expose REST APIs using `@HandleGet`, `@HandlePost`, etc. API paths SHOULD start with `/api` because this is safest when
the backend also serves static content. Use a different base path only when explicitly requested.

### `@Path` Composition Rules

`@Path` values compose from outer to inner scope (package -> class -> method). Use these rules:

- A path starting with `/` resets the composed path.
- An empty `@Path` segment uses the simple package/class name.
- Method-level `@Path` appends to class-level `@Path` unless it starts with `/`.

```kotlin
@Path("/api")
class ProjectsEndpoint {

    @Path("projects")
    @HandleGet
    fun list(): List<Project> = TODO() // -> /api/projects

    @Path("/health")
    @HandleGet
    fun health(): String = "OK" // -> /health (reset)
}
```

[//]: # (@formatter:off)
```kotlin
@Component
@Path("/api/projects")
class ProjectsEndpoint {
    @HandlePost
    fun createProject(details: ProjectDetails): ProjectId {
        val id = Fluxzero.generateId(ProjectId::class)
        Fluxzero.sendCommandAndWait(CreateProject(id, details))
        return id
    }
}
```
[//]: # (@formatter:on)

### Route Matching Rules

`@Handle...` paths support literal segments, `{name}` path parameters, `{name:regex}` constrained parameters, and `*`
wildcards.

- A non-final `*` matches within one path segment, for example `/api/meters/*/readings`.
- A final `*` matches the rest of the path and is mainly useful for static or SPA fallback routes.
- Optional path fragments use square brackets, for example `/api/users[/{id}]` matches both `/api/users` and
  `/api/users/42`.
- Trailing slashes on non-root paths are ignored, so `/users` and `/users/` match the same route.
- If multiple handlers match, Fluxzero selects the most specific route. Literal segments win over path parameters,
  constrained parameters win over plain parameters, and wildcard/catch-all routes are treated as fallbacks.
- Example order for `/api/projects/active`: `/api/projects/active`, then `/api/projects/{id:[a-z]+}`, then
  `/api/projects/{id}`, then `/api/projects/*`.

### Automatic `HEAD` and `OPTIONS`

Fluxzero can derive HTTP helpers from route declarations:

- `HEAD` may use the matching `GET` handler when no explicit `@HandleHead`, `@HandleWeb(method = "HEAD")`, or `ANY`
  route matches. The response keeps status and headers, but has no body.
- `OPTIONS` may return `204 No Content` with an `Allow` header when no explicit `@HandleOptions`,
  `@HandleWeb(method = "OPTIONS")`, or `ANY` route matches.
- Explicit handlers win, including wildcard handlers in another handler class in the same application.
- In multi-service setups, disable generated helpers with `autoHead = false` and/or `autoOptions = false` on routes
  that should leave `HEAD` or `OPTIONS` to another application.
- If requests enter through `fluxzero-proxy`, configured and allowed CORS preflight requests are answered by the proxy
  before they reach the runtime; automatic `OPTIONS` only applies to forwarded `WebRequest`s.

### API Documentation and OpenAPI

Fluxzero can extract a format-neutral `ApiDocCatalog` from web handlers and render it as OpenAPI 3.0.1 JSON.
OpenAPI 3.1 can be enabled with `OpenApiOptions` or `-Afluxzero.openapi.specVersion=3.1.0`.

- Prefer automatic inference from `@Handle...`, `@Path`, and web parameter annotations.
- Generated API docs are opt-in: only endpoints with `@ApiDoc` on a super-package/package, handler class, or handler
  method are included. Empty `@ApiDoc` is enough when all endpoint metadata can be inferred.
- Use `@ApiDoc` only for summaries, descriptions, operation ids, tags, operation security requirements, deprecation
  metadata, or schema hints that cannot be inferred.
  It may also document fields, parameters, record components, and type arguments such as
  `List<@ApiDoc(description = "Connection item") Connection>`; prefer this over OpenAPI-specific array annotations.
  For dependency-free schema metadata, use its optional `type`, `format`, `example`, `defaultValue`, `minimum`,
  `maximum`, `allowableValues`, `required`, `implementation`, `oneOf`, and `additionalProperties` attributes instead
  of Swagger `@Schema`. Use `additionalProperties = ApiDoc.AdditionalProperties.DENY` only when runtime
  deserialization rejects unknown fields, and close every alternative of a `oneOf` union separately.
- Use repeatable `@ApiDocResponse` annotations for additional status/error responses, or to describe an inferred
  response without repeating its body type. Use `ref = "error"` to reference `#/components/responses/error`.
- Use `@ApiDocExclude` to exclude package/class/method endpoints or model fields/record components/parameters from
  generated docs only; it does not disable runtime handling.
- Use `@ApiDocInfo` on a package or handler type for document-level metadata such as title, version, description,
  contact, logo, servers, top-level security requirements, shared components via `@ApiDocComponent`, and top-level
  vendor extensions. Prefer this over external Swagger configuration files.
- Set `@ApiDocInfo(serveOpenApi = true)` to expose the generated spec through an internal `@NoUserRequired` web
  endpoint. The default `openApiPath` is `openapi.json`, resolved relative to the `@Path` value on the same package or
  handler type; use an absolute path to serve from the application root.
- Set `@ApiDocInfo(serveApiReference = true)` to expose a small HTML API reference page for the same document. The
  default `apiReferencePath` is `docs`, resolved relative to the same `@Path`; enabling this also serves the OpenAPI
  JSON document. The default renderer is Redoc; `ApiReferenceRenderer.SCALAR` and `SWAGGER_UI` are also available.
  Renderer assets are referenced by URL and are not bundled by the SDK; use `apiReferenceScriptUrl` and
  `apiReferenceStylesheetUrl` for self-hosted assets.
- Jakarta validation annotations on endpoint parameters and model fields/record components are reflected in schemas
  where possible, including required flags, numeric bounds, sizes, patterns, and email format. `@Size` maps to
  length constraints for text, item constraints for arrays/collections, and property constraints for maps.
- Required metadata on a body or body/form parameter sets `requestBody.required: true`; a body without such metadata
  remains optional. Map-value type-use constraints apply to `additionalProperties`. OpenAPI 3.1 also emits supported
  string-compatible map-key constraints as `propertyNames`; OpenAPI 3.0 omits that unsupported keyword.
- Jackson polymorphism with a real type property retains its discriminator and mapping. `Id.DEDUCTION` is represented
  only by its `oneOf` alternatives and never by a synthetic discriminator.
- Array properties in response models are required by default; array properties in input models must be made required
  explicitly with validation or `@ApiDoc(required = true)`.
- Render JSON with `OpenApiRenderer.render(...)`, `renderJson(...)`, or `renderPrettyJson(...)` and configure global
  title/version/servers with `OpenApiOptions`.
- When annotation processing is enabled, `OpenApiProcessor` generates `META-INF/fluxzero/openapi.json` for modules that
  contain web handlers opted in with `@ApiDoc`. Configure it with javac options like `-Afluxzero.openapi.title=...`,
  `-Afluxzero.openapi.version=...`, `-Afluxzero.openapi.servers=...`, `-Afluxzero.openapi.specVersion=3.1.0`, or
  disable it with `-Afluxzero.openapi.enabled=false`.
- The automatic endpoint discovers every `META-INF/fluxzero/openapi.json` visible to the handler classloader and merges
  compatible paths, components, and metadata in stable resource order. Exact duplicates are accepted; conflicting
  values and duplicate operation ids fail during handler registration with source and JSON-path context. A manual
  document at the same path follows these rules. Spring Boot nested JARs are discovered normally. A classic shaded JAR
  must preserve overlapping resources itself; an application-configured Maven Shade `AppendingTransformer` is
  supported because consecutive JSON documents are read separately.
- If route paths depend on runtime `@Path` properties, use `ApiDocExtractor.extract(handlerInstance)` for exact runtime
  docs; the compile-time processor can only see static annotation values.

---

<a name="http-mapping"></a>

The inbound HTTP proxy publishes requests and body chunks with `Guarantee.STORED`, using the SDK transport's
acknowledgment and retry flow. Publication failures fail a still-pending HTTP response; a business response or request
timeout does not wait for a storage acknowledgment. This adds no HTTP-level retry or exactly-once guarantee across
Runtime replacement: keep externally visible effects replay-safe when an unconfirmed append is retried.

## HTTP Status Mapping

A matched route with an unreadable body returns HTTP 400 without invoking the endpoint, including with a configured UserProvider. The default deserialization response is a fixed request-format message; internal causes remain available for diagnosis.


Fluxzero's `DefaultWebResponseMapper` automatically maps every endpoint handler result or exception to the outgoing
HTTP response:

| Result / Exception                                  | HTTP Status / Behavior       |
|:----------------------------------------------------|:-----------------------------|
| Existing `WebResponse`                              | Returned as provided; `HEAD` has no body |
| **Object** (non-null)                               | `200 OK`                     |
| **null** (`Unit`)                                   | `204 No Content`             |
| `ValidationException` or `DeserializationException` | `400 Bad Request`            |
| `UnauthenticatedException` or `UnauthorizedException` | `401 Unauthorized`         |
| `FunctionalException` (other)                       | `403 Forbidden`              |
| `TimeoutException`                                  | `503 Service Unavailable`    |
| Any other `Throwable`                               | `500 Internal Server Error`  |

**Agent default:** return an ordinary payload or `Unit` and let known exceptions propagate. Do not add endpoint
`try/catch` blocks or construct a `WebResponse` merely to reproduce one of these mappings. For example, automatic
payload or parameter validation raises `ValidationException`; the client already receives `400 Bad Request`.
Return a full `WebResponse` only when an endpoint needs a non-default status, payload, or headers. To change mapping
rules application-wide, use `replaceWebResponseMapper(...)`; in Spring, provide a `WebResponseMapper` bean.

Validation, authentication, authorization and other functional exceptions expose their public message.
Deserialization failures use a fixed request-format message. Timeouts use a fixed retry-later message, while unexpected
exceptions produce a generic 500 response without exposing internal details.

Automatically mapped web responses also perform best-effort content negotiation from the request `Accept` header:
regular objects support `application/json`, strings support `text/plain` and JSON strings, and `ByteArray`/`InputStream`
support `application/octet-stream`. Explicit `WebResponse` `Content-Type` headers always win. If no supported
representation matches, keep the normal default instead of expecting `406 Not Acceptable`.

---

<a name="advanced-endpoints"></a>

## Advanced Endpoint Patterns

### Parameter Injection

Use annotations to inject specific parts of the HTTP request:

- **@PathParam**: Extracts values from the URL path template (e.g., `/api/users/{id}`). Percent-decodes once as UTF-8 after raw-path matching, preserving literal `+`; do not decode the injected value again.
- **@QueryParam**: Extracts values from the query string (e.g., `?name=Charlie`).
- **@HeaderParam**: Extracts values from HTTP headers.
- **@FormParam**: Extracts values from `application/x-www-form-urlencoded` bodies or `multipart/form-data` parts.
- **@BodyParam**: Extracts fields from a JSON request body.

For multipart uploads, use `@FormParam String` for text fields, `@FormParam ByteArray` or `@FormParam InputStream` for
file contents, or `@FormParam WebFormPart` when the handler needs the filename, content type, or part headers.

Large request-body chunking in `fluxzero-proxy` is opt-in via `FLUXZERO_PROXY_REQUEST_CHUNKING_ENABLED=true`; tune the
chunk size with `FLUXZERO_PROXY_REQUEST_CHUNK_SIZE`. Leave chunking disabled for deployments that may still route web
requests to older SDK clients. When enabled, `InputStream` handlers can consume chunked request bodies incrementally;
typed parameters, `@BodyParam`, `@FormParam`, form objects, and multipart parameters aggregate before invocation and
remain bounded by the configured request-body limits.

These injected parameters can also use standard validation annotations directly, for example
`@PathParam @Positive id: Long` or `@QueryParam @NotBlank search: String`.

[//]: # (@formatter:off)
```kotlin
@HandlePost("/{userId}/avatar")
fun uploadAvatar(
    @PathParam userId: UserId,
    @FormParam image: WebFormPart,
    @HeaderParam("Content-Type") contentType: String
) {
    // ...
}
```
[//]: # (@formatter:on)

[//]: # (@formatter:off)
```kotlin
@HandleGet("/projects/{id}")
fun getProject(@PathParam @Positive id: Long): Project {
    // ...
}
```
[//]: # (@formatter:on)

[//]: # (@formatter:off)
```kotlin
@HandlePost("/bookings")
fun createBooking(
    @BodyParam hotelId: HotelId,
    @BodyParam roomId: RoomId,
    @BodyParam details: BookingDetails
): BookingId {
    // JSON body contains hotelId, roomId and details
    TODO()
}
```
[//]: # (@formatter:on)

---

<a name="serve-static"></a>

A handler with `@HandleGet` but no mapping value or `@Path` serves the root `/`.

### @ServeStatic

`@ServeStatic` also works on a class-registered `@SocketEndpoint`: assets are served independently of session
creation and closure. A class/package `@Path` contributes to the static mount; test HTTP and socket routes together.

Static responses use a content-based ETag for the selected identity, gzip, or Brotli file. `If-None-Match` takes
precedence over `If-Modified-Since` on conditional GET/HEAD. Digests for immutable entries in regular JARs opened
by the handler are reused until that archive is closed; reopening computes fresh digests. The cache retains entry
paths and digests, not bodies. Filesystem overrides, exploded classpaths and externally managed nested JAR resources
are read with bounded memory on every request. Bodies remain streamed. Keep archives immutable while open and
other files stable until pending responses finish. Prefer fingerprinted URLs with suitable cache lifetimes for
large or frequently requested files.

`WebResponse.builder().contentType(...)` replaces an inferred or previously configured type, before or after
`payload(...)`. Generic `header(...)` calls remain additive, including multiple `Set-Cookie` values.

Serves static assets (like a frontend) from the classpath.

Routing safety notes:

- `@ServeStatic` defaults to `resourcePath = "/static"` and `ignorePaths = "/api/*"` (from `ServeStatic` annotation
  defaults).
- This means static serving ignores `/api/...` by default, so API handlers under `/api` will not clash with static
  fallback routes.
- Clean URLs are enabled by default: extensionless requests try the exact path, `<path>.html`,
  `<path>/index.html`, and then the configured fallback file. Set `cleanUrls = false` to disable this behavior.
- Recommended convention: keep HTTP APIs under `/api` and reserve non-`/api` paths for SPA/static routes.
- If you use a different API prefix, set `ignorePaths` explicitly.
- In Fluxzero Cloud, you can still expose a separate API host through proxy mapping (for example
  `api.domain.com -> domain.com/api`).

[//]: # (@formatter:off)
```kotlin
@Component
@ServeStatic
class UiEndpoint
```
```kotlin
@Component
@ServeStatic("/ui")
class UiEndpoint
```
[//]: # (@formatter:on)

<a name="websocket"></a>

### WebSocket

Use `@SocketEndpoint` for bi-directional communication. Unlike other components, these are often implemented as
`data classes` to hold the `SocketSession` state. The `@SocketEndpoint` handles session lifecycle events and message
processing, while typically being reached via a path like `/api/ws/...`.

Non-socket handlers on the same endpoint, such as `@HandleEvent`, can also use `@Association` to route only to
matching open endpoint instances. Parameter-level `@Association` works here too and uses the resolved parameter value.

[//]: # (@formatter:off)
```kotlin
@SocketEndpoint
@Path("/api/ws/notifications")
data class NotificationSocket(val session: SocketSession) {
    companion object {
        @HandleSocketOpen
        @JvmStatic
        fun onOpen(session: SocketSession): NotificationSocket {
            return NotificationSocket(session)
        }
    }

    @HandleSocketMessage
    fun onMessage(message: String) {
        Fluxzero.publishEvent(UserMessage(message))
    }

    @HandleNotification
    fun onNotification(event: CreateOrder) {
        session.send(event)
    }
}
```
[//]: # (@formatter:on)

---

### Handling Multiple Payloads

<a name="multiple-payloads"></a>

You can use a single handler method to listen to multiple payload types using the `allowedClasses` attribute. This is
particularly useful for generic actions (e.g., deleting a stateful saga if any of several events happen).

When using multiple classes, the payload is typically not injected as a parameter.

[//]: # (@formatter:off)
```kotlin
@HandleEvent(allowedClasses = [OrderCancelled::class, OrderExpired::class])
fun onOrderFinished() {
    // Logic to handle any of the specified event types
}
```
[//]: # (@formatter:on)

The same works for resolved parameters such as `@Trigger @Association("orderId") command: SendOrder`.

---

<a name="handler-interceptors"></a>

### Handler Interceptors

Handler interceptors wrap around the **execution of a handler method**.

- **Typical Use Cases**: Custom validation, auditing, or modifying handler results.
- **Out-of-the-box**: Fluxzero provides many interceptors automatically, such as logging and standard validation.
- **Registration**: `builder.addHandlerInterceptor(interceptor)`.

[//]: # (@formatter:off)
```kotlin
class ValidationInterceptor : HandlerInterceptor {
    override fun interceptHandling(
        next: Function<DeserializingMessage, Any>,
        invoker: HandlerInvoker
    ): Function<DeserializingMessage, Any> {
        return Function { message ->
            // Logic before handler
            val result = next.apply(message)
            // Logic after handler
            result
        }
    }
}
```
[//]: # (@formatter:on)

---

<a name="routing-keys"></a>

### Routing Keys (Client-side Filtering)

When a handler is configured with `ignoreSegment = true` (on a `@Consumer`), it receives messages from all segments. You
can use `@RoutingKey("propertyX")` on the **handler method** to perform client-side filtering.

- **Effect**: The handler will only be invoked if the message's routing key (or a property in metadata/payload) matches
  the specified value.
- **Stateful Handlers**: For `@Stateful` handlers, the **Saga ID** is used automatically to decide whether to handle a
  message; `@RoutingKey` is not required on the method in this case.

For more on how segments are assigned, see [Sending: Routing Keys](sending.md#routing-keys).

---

<a name="retroactive-updates"></a>

### Retroactive Updates

If you need to retroactively update a collection of documents or handle errors in historical data, you can use the
Replay mechanism. See [Tracking: Replays](tracking.md#replays) for more details.

---

<a name="identifiers"></a>

## Identifiers

Fluxzero uses strongly typed identifiers.

[//]: # (@formatter:off)
```kotlin
class ProjectId(id: String) : Id<Project>(id)
```
[//]: # (@formatter:on)

**Important**: Always use `Fluxzero.generateId(ProjectId::class)` to create new IDs.

---

<a name="common-pitfalls"></a>

## Common Pitfalls

- **Infrastructure in Handlers**: Don't build 'services' or use SQL. Use queries or load entities directly.
- **Aggregates Handling Messages**: Aggregates should be kept as "dumb" immutable state holders.

### Public error messages

Keep explicit `FunctionalException` messages suitable for callers: HTTP and socket request replies preserve them.
SDK-generated authentication/role-denial messages omit user IDs and handler names, including automatic handshakes.
HTTP deserialization failures use a fixed 400 request-format message; unexpected HTTP failures use a fixed 500
message. Automatic `SocketResponse.error` replies use `Request failed` for technical failures and retain the request
ID. The original technical socket cause is logged internally, without copying request/response bodies into
failed-send or unmatched-response logs. Validation paths/map keys remain useful field identifiers. Explicit
responses, custom mappers and application-written diagnostic messages remain application-controlled.

## Local handler requirement in tests

`@LocalOnly` prevents external fallback; it does not register or promote a handler. Use an actual
`@LocalHandler` or an ordinary self-handling payload. A `@TrackSelf` method remains tracked unless it is explicitly
registered locally. Synchronous fixture tracking simulation does not satisfy a missing local handler: both fixture
modes reject such requests immediately without waiting for an external consumer. Explicit local registrations and
ordinary tracked messages retain their existing behavior, including when a dispatch interceptor replaces a
local-only payload with an unmarked type.
