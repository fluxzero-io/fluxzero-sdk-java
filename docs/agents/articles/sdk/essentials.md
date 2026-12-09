# What to use for what

The standard way to build each part of a Fluxzero application. Every row names one construct and the article that
documents it. Where several routes would work, use the one listed here. The tables up to "Less common" are the
standard for every application; "Less common" lists what exists for needs that come up less often.

Before writing the first class of a kind, read `/docs/sdk/essentials/example-app`: one small application with a
complete Model, command, query, handler, stateful handler, web endpoint and test.

## Domain modelling

| Need | Use | Reference |
| --- | --- | --- |
| Domain state that is stored and changed by commands | An immutable `@Model` record for each thing with its own identity, such as an order, a shipment or a task; never one Model that contains the others | `/docs/sdk/models` |
| The identity of a Model | `@EntityId` on a field of its typed ID class, such as `OrderId` | `/docs/sdk/entities/ids` |
| A Model that belongs to another, such as a task in a project | Its own `@Model` with a `@Parent` field holding the owner's typed ID; the owner gets no collection field | `/docs/sdk/entities/relationships` |
| A Model that belongs to several others, such as a task in a project and in a sprint | One `@Parent` field per owner | `/docs/sdk/entities/relationships` |
| Move a Model to another owner | Change its `@Parent` ID in an `@Apply` | `/docs/sdk/entities/relationships` |
| Descriptive data of one Model, such as a name and address | A plain value record as a field of the Model, without annotation | `/docs/sdk/models/state-java` |
| Create, change or delete a Model | `@Apply` in the command; no command handler | `/docs/sdk/reference/apply` |
| Change several Models in one atomic step | Several `@Apply` methods in the same command | `/docs/sdk/models/actions-java` |
| Refuse a command because of the Model's current state | `@AssertLegal` in the command, with the Model as parameter | `/docs/sdk/entities/assert-legal` |
| One rule that guards a Model and everything below it | `@AssertLegal(cascade = true)` on the Model | `/docs/sdk/models/actions-java` |
| Use a Model's parents or children in a rule or handler | A `Graph<T>` parameter | `/docs/sdk/models/graphs-java` |
| Read a Model in a handler, `@Apply` or `@AssertLegal` | A parameter of the Model type; it is found by the ID in the message, and a parent through the `@Parent` of that Model; no load call | `/docs/sdk/models/graphs-java` |
| One nested document of an owner with its children, for a screen or API | Return `Fluxzero.loadGraph(id)`; children appear under the `pathInParent` of their `@Parent` | `/docs/sdk/models/graphs-java` |

## Requests: commands and queries

| Need | Use | Reference |
| --- | --- | --- |
| Check that a command or query is well-formed | JSR 380 annotations (`@NotNull`, `@NotBlank`, `@Valid`, `@AssertTrue`) on fields and methods | `/docs/sdk/validation` |
| Define a query and the type of its result | A payload that implements `Request<T>` | `/docs/sdk/messages/queries` |
| Answer a query | `@HandleQuery` inside the query payload | `/docs/sdk/messages/queries/self-handling` |
| Handle a command that does not change a Model, such as a call to another system | `@HandleCommand` inside the command payload | `/docs/sdk/messages/commands/self-handling` |
| Call an external HTTP API | `Fluxzero.sendWebRequestAndWait(...)` inside such a command or query | `/docs/sdk/web/outbound-requests` |

## Sending and handling messages

| Need | Use | Reference |
| --- | --- | --- |
| Send a command or query and use the result | `Fluxzero.sendCommandAndWait(...)`, `Fluxzero.queryAndWait(...)`; the sender never knows where it is handled | `/docs/sdk/messages` |
| Announce a fact that is not a Model change | `Fluxzero.publishEvent(...)` | `/docs/sdk/messages/events` |
| React after something happened | `@HandleEvent` in a handler class; an applied command arrives as the event | `/docs/sdk/handlers` |
| Give a handler class its own position in the message log, threads or error handling | `@Consumer(name = ...)` on the class | `/docs/sdk/tracking` |
| React when a handler failed | `@HandleError` | `/docs/sdk/handlers/error-corrections` |

## Reacting to Model changes

| Need | Use | Reference |
| --- | --- | --- |
| The Model as it was when the event happened, even when the handler runs later | A `Graph<T>` parameter, or `Fluxzero.loadGraph(id)` inside the event handler: it holds the state right after the event and `previous()` the state before it; call `current()` only when the latest state is needed | `/docs/sdk/entities/graph-events` |
| Every change to a Model and the Models below it, without listing the event types | An `@HandleEvent` method whose only payload parameter is a `Graph<T>` | `/docs/sdk/entities/graph-events` |
| An event that must reach every running instance of the application, such as for WebSocket updates | `@HandleNotification` instead of `@HandleEvent` | `/docs/sdk/handlers/specialized` |

## Stateful handlers

A `@Stateful` class is a handler that is stored between messages. `@Association` selects which stored instance
receives a message. A handler that returns the type stores that value; returning `null` deletes it.

| Need | Use | Reference |
| --- | --- | --- |
| A view of the data that the Models do not give, such as totals or a list shaped for one screen | `@Stateful` updated by `@HandleEvent`, then found with `Fluxzero.search` | `/docs/sdk/search/current-projections` |
| Connect domains, or your domain with an external system, over several messages | `@Stateful` with an `@Association` for each identifier the other side uses | `/docs/sdk/sagas` |

Use a plain handler class when one message is enough to decide what to do. Keep business facts in Models.

## Deadlines and scheduling

| Need | Use | Reference |
| --- | --- | --- |
| Start, move or cancel delayed work that follows from a Model's state | `@Deadline` on the Model; returning `null` cancels | `/docs/sdk/guides/schedule-and-cancel-deadline` |
| Do the work when the deadline arrives | `@Apply` in the payload that the `@Deadline` method returns; it arrives as a command, so no `@HandleSchedule` | `/docs/sdk/guides/schedule-and-cancel-deadline` |
| Work that repeats | `@Periodic` on the payload, handled with `@HandleSchedule` | `/docs/sdk/scheduling/periodic-controls` |
| Delayed work that no Model owns | `Fluxzero.scheduleCommand(...)`, `Fluxzero.schedule(...)`, `Fluxzero.cancelSchedule(...)` | `/docs/sdk/scheduling` |

## Search

| Need | Use | Reference |
| --- | --- | --- |
| Make a Model findable by more than its ID | `@Model(searchable = true)` | `/docs/sdk/models/configuration` |
| Keep searches on a root with its children fast | `graphProjection = @GraphProjection(mode = GraphProjectionMode.ASYNC)` on the root Model, which stores the composed Graph | `/docs/sdk/entities/graph-search` |
| Find, filter, sort, page or count | `Fluxzero.search(Type.class)` in a query | `/docs/recipes/search-list-count` |
| Sort or filter by range on a field | `@Sortable` on the field | `/docs/sdk/search/sorting` |
| Filter on categories and count per category | `@Facet` on the field | `/docs/sdk/search/facets` |

## Web

| Need | Use | Reference |
| --- | --- | --- |
| An HTTP endpoint | `@Path` on a handler class with `@HandleGet`, `@HandlePost`, ... methods that only send a command or query | `/docs/sdk/web` |
| Values from the path or query string | `@PathParam`, `@QueryParam` on method parameters | `/docs/sdk/web/routing-and-binding` |
| A response with a specific status, headers or content type | Return a `WebResponse` | `/docs/sdk/web` |
| An endpoint that works without a signed-in user | `@NoUserRequired` | `/docs/sdk/validation` |
| An open connection to the browser | `@SocketEndpoint` | `/docs/sdk/web` |

## User based behavior

| Need | Use | Reference |
| --- | --- | --- |
| Know who sent the message | A `Sender` parameter; never a user ID in the payload | `/docs/sdk/authentication/authorization` |
| Require a signed-in user | `@RequiresUser` on the package | `/docs/sdk/validation` |
| Require a role | `@RequiresRole(Role.X)` from the starter app, the enum form of `@RequiresAnyRole` | `/docs/sdk/authentication/authorization` |
| Access that depends on the Model, such as ownership | `@AssertLegal` with `Sender` and the Model as parameters | `/docs/sdk/entities/assert-legal` |
| Leave parts out of a result depending on the user | `@FilterContent` | `/docs/sdk/validation` |

## Versioning

| Need | Use | Reference |
| --- | --- | --- |
| Mark that the stored shape of a type changed | `@Revision` on the type | `/docs/sdk/serialization` |
| Read data that was stored in an older shape | `@Upcast` | `/docs/sdk/serialization` |

## In every application: do not write your own

Every application needs these. Use what Fluxzero provides instead of a utility, wrapper or convention of your own.

| Need | Use | Reference |
| --- | --- | --- |
| A type for identifiers | A class that extends `Id<T>`, such as `OrderId extends Id<Order>` | `/docs/sdk/entities/ids` |
| A new unique identifier | `Fluxzero.generateId(OrderId.class)` where the command is created | `/docs/sdk/entities/ids` |
| The current time | `Fluxzero.currentTime()`, or an `Instant` parameter for the time of the message | `/docs/sdk/scheduling` |
| Configuration values and secrets | `ApplicationProperties.getProperty(...)` and `requireProperty(...)` | `/docs/sdk/configuration/properties` |
| Convert objects to and from JSON | `JsonUtils` | `/docs/sdk/serialization` |
| Money and other exact decimal values | `Decimal` | `/docs/sdk/serialization/decimal` |
| Two commands that decide on the same state at the same time | Nothing; the later one is evaluated again on the new state | `/docs/sdk/models/conflicts` |
| Common formats without a custom validator | `@Length`, `@Range`, `@URL`, `@UUID`, `@UniqueElements` from the SDK | `/docs/sdk/validation` |
| An error that the caller is allowed to see | A `FunctionalException`, such as `IllegalCommandException` | `/docs/sdk/models/actions-java` |

## Testing

| Need | Use | Reference |
| --- | --- | --- |
| Test behavior with given, when and expect | `TestFixture.create()` | `/docs/sdk/testing` |
| Test input and expected output from files | A string ending in `.json` as argument of any given, when or expect method | `/docs/sdk/testing/json-fixtures` |
| Test over time | `atFixedTime(...)`, `whenTimeElapses(...)`, `whenTimeAdvancesTo(...)` | `/docs/sdk/testing/scenario-phases` |
| Test as a specific user | The `...ByUser` variants, such as `whenCommandByUser(user, command)` | `/docs/sdk/testing/http-authentication` |
| Stand in for an external HTTP service | A handler class in the fixture with `@HandlePost("https://...")` | `/docs/sdk/testing/http-stubs` |

## Less common: only when a requirement asks for it

Not part of the standard. Do not reach for these by default, and do not build your own version when a requirement
does ask for one.

| Need | Use | Reference |
| --- | --- | --- |
| **Domain modelling** | | |
| A second identifier that also finds the Model | `@Alias` on the field | `/docs/sdk/entities/ids` |
| A child that must have a live parent, a maximum number of children, or a parent that cannot be deleted while children exist | `required`, `maxChildren`, `preventParentDeletion` on `@Parent` | `/docs/sdk/entities/relationships` |
| A child that survives the deletion of its parent | `@Parent(deleteOnParentDeletion = false)`; by default deleting a parent deletes its children | `/docs/sdk/entities/relationships` |
| Ignore, replace or split a command before it is applied | `@InterceptApply` in the command | `/docs/sdk/entities/intercept-apply` |
| A field in the nested document from `Fluxzero.loadGraph` that is derived from a parent or child | `@GraphProperty` on a method of the Model | `/docs/sdk/models/recipes-java` |
| Earlier states of a Model and its relations | `Graph.previous()` and `Fluxzero.loadGraphAt(...)` | `/docs/sdk/models/temporal-graphs` |
| **Sending and handling messages** | | |
| Send a command without waiting for it | `Fluxzero.sendAndForgetCommand(...)` | `/docs/sdk/messages/commands` |
| Handle all messages about the same thing in order | `@RoutingKey` on the property that identifies it; Model commands do this automatically | `/docs/sdk/tracking` |
| A handler whose result comes later | Return a `CompletableFuture` | `/docs/sdk/handlers` |
| Observe a command or query without answering it | `passive = true` on the handler annotation | `/docs/sdk/handlers` |
| A message that may only be handled inside this application | `@LocalOnly` on the payload | `/docs/sdk/messages/local-only` |
| Handle in the thread that sends, without the message log | `@LocalHandler` on a handler class | `/docs/sdk/handlers` |
| Handle a self-handling payload through the message log instead of locally | `@TrackSelf` on the payload | `/docs/sdk/messages/commands/self-handling` |
| Get the message that caused the current one | A `@Trigger` parameter | `/docs/sdk/handlers/error-corrections` |
| Publish to and handle from a message log of your own | `Fluxzero.get().customGateway(topic)`, `@HandleCustom` | `/docs/sdk/messages/custom-topics` |
| The same behavior around every handler or every sent message | `HandlerInterceptor`, `DispatchInterceptor` | `/docs/sdk/extensions/interceptors` |
| A custom type as handler parameter | `ParameterResolver` | `/docs/sdk/configuration/advanced-builder` |
| Remember a computed value for a while | `Fluxzero.memoize(...)` | `/docs/sdk/messages/queries` |
| Trace which message caused which | Automatic; read it with `Fluxzero.currentCorrelationData()` | `/docs/sdk/tracking` |
| **Search** | | |
| Find roots by the content of their children | `Fluxzero.searchGraph(Root.class)` | `/docs/sdk/entities/graph-search` |
| Keep a field out of the index | `@SearchExclude`; `@SearchInclude` to bring one back | `/docs/sdk/entities/graph-search` |
| Store a searchable document that is not a Model or stateful handler | `Fluxzero.index(...)` | `/docs/sdk/search/manual-indexing` |
| Change documents that are already stored | `@HandleDocument` that returns the changed document | `/docs/sdk/search/document-lifecycle` |
| **Web** | | |
| Values from headers, cookies, forms or part of the body | `@HeaderParam`, `@CookieParam`, `@FormParam`, `@BodyParam` | `/docs/sdk/web/routing-and-binding` |
| Serve a frontend or other static files | `@ServeStatic` | `/docs/sdk/web/advanced-transport` |
| OpenAPI documentation for endpoints | `@ApiDoc` | `/docs/sdk/web/api-discovery` |
| **Data protection and versioning** | | |
| Keep a sensitive value out of the message log | `@ProtectData` on the field; `@DropProtectedData` on the handler that uses it last | `/docs/sdk/validation/protected-data` |
| Give a reader that expects an older shape what it expects | `@Downcast` | `/docs/sdk/serialization` |
| A secret in a properties file | A value that starts with `encrypted`; `ApplicationProperties` decrypts it | `/docs/sdk/configuration/encrypted-properties` |
| **Metrics** | | |
| Application metrics | `Fluxzero.publishMetrics(...)` | `/docs/sdk/metrics` |
| Timing and counts of handlers, searches and commits | Automatic; handle them with `@HandleMetrics` | `/docs/sdk/metrics/built-in` |
| **Testing** | | |
| Test what depends on tracked delivery, such as `@HandleError` | `TestFixture.createAsync()` | `/docs/sdk/testing` |
| Test an upcaster | `whenUpcasting(...)` | `/docs/sdk/testing/revisioned-json` |

## Do not

| Do not | Instead |
| --- | --- |
| Put a list of child objects in a Model, or keep adding state to one root Model | A separate `@Model` per child with a `@Parent`; a nested view comes from `Graph<T>` |
| Write a `@HandleCommand` that loads a Model and applies the command | Put `@Apply` in the command; it is handled automatically |
| Load, search, call services, read the clock or generate IDs inside `@Apply` | Pass the value in the command or inject it; `@Apply` runs again on replay |
| Check business rules in an endpoint or handler | `@AssertLegal` in the command |
| Call `Fluxzero.schedule` or `cancelSchedule` for work a Model owns | `@Deadline` on the Model |
| Put the sender's user ID in a command or query | Inject `Sender` |
| Inject a service bean that calls an external API | A self-handling command or query |
| Add `@TrackSelf` or `@LocalHandler` to a self-handling payload by default, or `@Consumer` to the payload instead of a handler class | Leave the payload without them; it is handled locally until it must go through the message log |
| Fetch everything and filter, sort or count in Java | Put the constraints in `Fluxzero.search` |
| Use `@Stateful` for business facts | A `@Model` |
| Use `@Aggregate` for new state | `@Model`; `@Aggregate` is legacy |
| Use `Instant.now()` | `Fluxzero.currentTime()` |
| Mock Fluxzero with Mockito | `TestFixture` |

## Guides

| Task | Article |
| --- | --- |
| **Messaging** | |
| Send messages | `/docs/sdk/messages` |
| Handle messages | `/docs/sdk/handlers` |
| Call an external API | `/docs/sdk/web/outbound-requests` |
| Receive webhooks | `/docs/sdk/web` |
| Send updates over WebSocket | `/docs/sdk/testing/websocket` |
| Use a message log of your own | `/docs/sdk/messages/custom-topics` |
| Let a new handler process existing messages, or replay an existing handler | `/docs/sdk/tracking` |
| Correct errors afterwards | `/docs/sdk/handlers/error-corrections` |
| Choose what happens when a handler fails | `/docs/sdk/tracking/error-policy` |
| Split a consumer, or merge two consumers | `/docs/sdk/tracking` |
| Use one handler for live and historical events | `/docs/sdk/tracking` |
| Intercept messages | `/docs/sdk/extensions/interceptors` |
| Add a custom handler parameter | `/docs/sdk/configuration/advanced-builder` |
| Publish and handle metrics | `/docs/sdk/metrics` |
| Use correlation data | `/docs/sdk/tracking` |
| **Scheduling** | |
| Schedule and cancel a deadline | `/docs/sdk/guides/schedule-and-cancel-deadline` |
| **Modelling and persistence** | |
| Model with Graphs | `/docs/sdk/models/graphs-java` |
| Choose between an event-sourced and a document-based Model | `/docs/sdk/models/configuration` |
| Check and change several Models atomically | `/docs/sdk/entities/global-invariants` |
| React to a Model change with its state before and after | `/docs/sdk/entities/graph-events` |
| Look at earlier states of a Graph | `/docs/sdk/models/temporal-graphs` |
| Choose a Model or Graph search | `/docs/sdk/entities/graph-search` |
| Build a view with a stateful handler | `/docs/sdk/search/current-projections` |
| Connect domains with a stateful handler | `/docs/sdk/sagas` |
| Wait for an asynchronous response | `/docs/sdk/workflows/correlation` |
| Migrate document collections | `/docs/sdk/operations/search-maintenance` |
| **Users and data** | |
| Set up roles | `/docs/sdk/authentication/authorization` |
| Filter content per user | `/docs/sdk/validation` |
| Keep personal data out of the message log | `/docs/sdk/validation/protected-data` |
| Erase a Model and its personal data | `/docs/sdk/models/migration` |
| Upcast stored data, downcast for older readers | `/docs/sdk/serialization` |
| **Testing** | |
| Test handlers | `/docs/recipes/test-behavior` |
| Test web endpoints | `/docs/sdk/testing/http` |
