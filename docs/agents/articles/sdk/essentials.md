# What to use for what

The standard way to build each part of a Fluxzero application. Every row names one construct and the article that
documents it. Where several routes would work, use the one listed here. The tables up to "Less common" are the
standard for every application; "Less common" lists what exists for needs that come up less often.

Fluxzero does the messaging, storage, scheduling, search and distribution over instances. The application code
holds only the customer's domain: Models, the commands and queries on them, and handlers that react. A handler can
run on another instance and later than the message was sent, so nothing is shared in memory and a sender never knows
where its message is handled.

Stay inside the SDK and keep it simple. When a requirement seems to need a technical construct of your own, such as
idempotency handling, a retry mechanism, a workflow engine or a cache, look on this page again. When Fluxzero does
not offer it or has a defect, do not stop: create an issue in the SDK repository on GitHub when you can, and continue
with the nearest standard construct. A small temporary workaround is fine. Do not implement the missing edge cases
yourself; what belongs in the SDK or the Runtime is not built for one application unless there is truly no other
way.

This page and the manuals do not list every option. Before you build something yourself, read the Javadoc of the
annotation or class you already use, and the articles under "More" in its manual. An attribute or a method often
does what you need, such as a size limit on a web request body or a stricter check of its JSON.

Before writing the first class of a kind, read `/docs/sdk/essentials/example-app`: one small application with the
package layout and a complete Model, command, query, handler, stateful handler, web endpoint and test.

This manual set assumes Fluxzero Cloud, which keeps the Runtime current. The application uses the newest defaults:
`fluxzero.defaults.version` is set to the current date in `yyyy.MM.dd` format (for example `2026.12.23`), as in the
starter application. An application on older defaults can behave differently in details; the Javadoc of
`ApplicationProperties.DEFAULTS_VERSION_PROPERTY` lists what changed in which version.

## Domain modelling

| Need | Use | Reference |
| --- | --- | --- |
| Domain state that is stored and changed by commands | An immutable `@Model` record for each thing with its own identity, such as an order, a shipment or a task; never one Model that contains the others | `/docs/sdk/manuals/model` |
| The descriptive data of a Model, which a user enters and edits | One value record, such as `OrderDetails`, as a field of the Model and of the commands that set it; ID, owner and status stay fields of the Model | `/docs/sdk/manuals/model` |
| The identity of a Model | `@EntityId` on the Model's ID field, whose type extends `Id<T>`, such as `OrderId` | `/docs/sdk/manuals/ids` |
| A Model that belongs to another, such as a task in a project | Its own `@Model` with a `@Parent` field holding the owner's typed ID; the owner gets no collection field | `/docs/sdk/manuals/parent` |
| A Model that belongs to several others, such as a task in a project and in a sprint | One `@Parent` field per owner | `/docs/sdk/manuals/parent` |
| Move a Model to another owner | Change its `@Parent` ID in an `@Apply` | `/docs/sdk/manuals/parent` |
| Descriptive data of one Model, such as a name and address | A plain value record as a field of the Model, without annotation | `/docs/sdk/manuals/model` |
| Create, change or delete a Model | `@Apply` in the command; no command handler | `/docs/sdk/manuals/apply` |
| Refuse a create of a Model that exists, or a change of one that does not | Nothing; an `@Apply` without the Model as parameter fails with `ModelErrors.ALREADY_EXISTS_EXCEPTION` when it exists, and one with the Model as parameter fails with a `NotFoundException` when it does not | `/docs/sdk/manuals/apply` |
| Create or update with one command, or use a Model that may not exist | `@Nullable` on the Model parameter | `/docs/sdk/manuals/apply` |
| Change several Models in one atomic step | Several `@Apply` methods in the same command | `/docs/sdk/manuals/apply` |
| Refuse a command because of the Model's current state | `@AssertLegal` in the command, with the Model as parameter; one method per rule, each throwing its own error | `/docs/sdk/manuals/assert-legal` |
| A rule that several commands share | `@AssertLegal` on the Model, with the command or an interface of those commands as parameter | `/docs/sdk/manuals/assert-legal` |
| One rule that guards a Model and everything below it | `@AssertLegal(cascade = true)` on the Model | `/docs/sdk/manuals/assert-legal` |
| Read a Model in a handler, `@Apply` or `@AssertLegal` | A parameter of the Model type; it is found by the ID in the message; no load call | `/docs/sdk/manuals/graph` |
| Read a parent or other ancestor of that Model | A parameter of the ancestor's type; it is found through the `@Parent` fields | `/docs/sdk/manuals/graph` |
| Use the children of a Model in a rule or handler | A `Graph<T>` parameter; only when a Model parameter does not give what is needed | `/docs/sdk/manuals/graph` |
| One nested document of an owner with its children, for a screen or API | Return `Fluxzero.loadGraph(id)`; children appear under the `pathInParent` of their `@Parent` | `/docs/sdk/manuals/parent` |

## Requests: commands and queries

| Need | Use | Reference |
| --- | --- | --- |
| Check that a command or query is well-formed | JSR 380 annotations (`@NotNull`, `@NotBlank`, `@Valid`, `@AssertTrue`) on fields and methods | `/docs/sdk/manuals/validation` |
| Define a query and the type of its result | A payload that implements `Request<T>` | `/docs/sdk/manuals/queries` |
| Answer a query | `@HandleQuery` inside the query payload | `/docs/sdk/manuals/queries` |
| Handle a command that does not change a Model, such as sending an email | `@HandleCommand` in a handler class; the command is in the command log and can be handled by another application | `/docs/sdk/manuals/handlers` |
| Call an external HTTP API | A command or query that only carries the request, with `@HandleCommand` or `@HandleQuery` inside the payload calling `Fluxzero.sendWebRequestAndWait(...)`; it is handled in the sending instance and is not in the command log | `/docs/sdk/manuals/web-requests` |

## Sending and handling messages

Every kind of message has its own handler annotation: `@HandleCommand`, `@HandleQuery`, `@HandleEvent`,
`@HandleNotification`, `@HandleSchedule`, `@HandleError`, `@HandleResult`, `@HandleMetrics`, `@HandleDocument`,
`@HandleCustom`, and for web `@HandleGet`, `@HandlePost` and the other methods, `@HandleSocketMessage` and the other
socket events, and `@HandleWebResponse`. The tables say which one is the standard for a need.

| Need | Use | Reference |
| --- | --- | --- |
| Send a command or query and use the result | `Fluxzero.sendCommandAndWait(...)`, `Fluxzero.queryAndWait(...)`; the sender never knows where it is handled | `/docs/sdk/manuals/sending` |
| Announce a fact that is not a Model change | `Fluxzero.publishEvent(...)` | `/docs/sdk/manuals/sending` |
| React after something happened | `@HandleEvent` in a handler class; the payload of an applied command arrives as the event | `/docs/sdk/manuals/handlers` |
| Get the sender, the time, the metadata or a Model in a method | A parameter of that type | `/docs/sdk/manuals/parameters` |
| Give a handler class its own position in the message log, threads or error handling | `@Consumer(name = ...)` on the class | `/docs/sdk/manuals/consumers` |
| Handle messages in order of another property than their routing key | `ignoreSegment = true` in `@Consumer`, and `@RoutingKey` on the handler method | `/docs/sdk/deep-dives/consumers` |
| React when a handler failed | `@HandleError`; a `@Trigger` parameter gives the message that failed | `/docs/sdk/manuals/errors` |

## Reacting to Model changes

| Need | Use | Reference |
| --- | --- | --- |
| An event for every Model change | Nothing; the payload of an applied command is published as event, and only when it changed a Model. No second event type that describes the new state | `/docs/sdk/manuals/apply` |
| The Model as it was when the event happened, even when the handler runs later | A `Graph<T>` parameter, or `Fluxzero.loadGraph(id)` inside the event handler: it holds the state right after the event and `previous()` the state before it; call `current()` only when the latest state is needed | `/docs/sdk/manuals/graph-history` |
| Every change to a Model and the Models below it, without listing the event types | An `@HandleEvent` method whose only payload parameter is a `Graph<T>` | `/docs/sdk/manuals/graph` |
| An event that must reach every running instance of the application, such as for WebSocket updates | `@HandleNotification` instead of `@HandleEvent` | `/docs/sdk/manuals/websocket` |

## Stateful handlers

A `@Stateful` class is a handler that is stored between messages. `@Association` selects which stored instance
receives a message. A handler that returns the type stores that value; returning `null` deletes it.

| Need | Use | Reference |
| --- | --- | --- |
| A view of the data that the Models do not give, such as totals or a list shaped for one screen | `@Stateful` updated by `@HandleEvent`, then found with `Fluxzero.search` | `/docs/sdk/manuals/stateful` |
| Connect domains, or your domain with an external system, over several messages | `@Stateful` with an `@Association` for each identifier the other side uses | `/docs/sdk/manuals/stateful` |

Use a plain handler class when one message is enough to decide what to do. Keep business facts in Models.

## Deadlines and scheduling

| Need | Use | Reference |
| --- | --- | --- |
| Start, move or cancel delayed work that follows from a Model's state | `@Deadline` on the Model; returning `null` cancels | `/docs/sdk/manuals/scheduling` |
| Do the work when the deadline arrives | `@Apply` in the payload that the `@Deadline` method returns; it arrives as a command, so no `@HandleSchedule` | `/docs/sdk/guides/schedule-and-cancel-deadline` |
| Work that repeats | `@Periodic` on the payload, handled with `@HandleSchedule` | `/docs/sdk/manuals/scheduling` |
| Delayed work that no Model owns | `Fluxzero.scheduleCommand(...)`, `Fluxzero.schedule(...)`, `Fluxzero.cancelSchedule(...)` | `/docs/sdk/manuals/scheduling` |

## Search

| Need | Use | Reference |
| --- | --- | --- |
| Make a Model findable by more than its ID | `@Model(searchable = true)` | `/docs/sdk/manuals/model` |
| Keep searches on a root with its children fast | `graphProjection = @GraphProjection(mode = GraphProjectionMode.ASYNC)` on the root Model, which stores the composed Graph | `/docs/sdk/manuals/search` |
| Find, filter, sort, page or count | `Fluxzero.search(Type.class)` in a query | `/docs/sdk/manuals/search` |
| Sort or filter by range on a field | `@Sortable` on the field | `/docs/sdk/manuals/search` |
| Filter on categories and count per category | `@Facet` on the field | `/docs/sdk/manuals/search` |

## Web

| Need | Use | Reference |
| --- | --- | --- |
| An HTTP endpoint | `@Path` on a handler class with `@HandleGet`, `@HandlePost`, ... methods that only send a command or query | `/docs/sdk/manuals/web` |
| Values from the path or query string | `@PathParam`, `@QueryParam` on method parameters | `/docs/sdk/manuals/web` |
| A response with a specific status, headers or content type | Return a `WebResponse` | `/docs/sdk/manuals/web` |
| An endpoint that works without a signed-in user | `@NoUserRequired` | `/docs/sdk/manuals/authorization` |
| An open connection to the browser | `@SocketEndpoint` | `/docs/sdk/manuals/websocket` |

## User based behavior

| Need | Use | Reference |
| --- | --- | --- |
| Know who sent the message | A parameter of the application's user ID type, such as `UserId`, in `@Apply`, `@AssertLegal` or any handler method; the ID class carries `@SenderId`. Never a user ID in the payload | `/docs/sdk/manuals/users` |
| More than the sender's ID, such as the role | A `Sender` parameter in `@AssertLegal` or a handler method; in `@Apply` use only the ID, so that rebuilding a Model never needs the user | `/docs/sdk/manuals/users` |
| Require a signed-in user | `@RequiresUser` on the package | `/docs/sdk/manuals/authorization` |
| Require a role | `@RequiresRole(Role.X)` from the starter app, the enum form of `@RequiresAnyRole` | `/docs/sdk/manuals/authorization` |
| Access that depends on the Model, such as ownership | `@AssertLegal` with `Sender` and the Model as parameters | `/docs/sdk/manuals/assert-legal` |
| Leave parts out of a result depending on the user | `@FilterContent` | `/docs/sdk/manuals/filter-content` |

## Versioning

| Need | Use | Reference |
| --- | --- | --- |
| Mark that the stored shape of a type changed | `@Revision` on the type | `/docs/sdk/manuals/versioning` |
| Read data that was stored in an older shape | `@Upcast` | `/docs/sdk/manuals/versioning` |

## Testing

| Need | Use | Reference |
| --- | --- | --- |
| Test behavior with given, when and expect | `TestFixture.create()` | `/docs/sdk/manuals/test-fixture` |
| A command, event, result, request body or anything else that a test gives or expects | A JSON file under `src/test/resources`, passed by its absolute resource path, such as `"/ordering/place-order.json"`, to any given, when or expect method | `/docs/sdk/manuals/test-json` |
| A small query in a test | Its constructor; use a JSON fixture for a larger query | `/docs/sdk/essentials/example-app` |
| An expected error | The constant from the domain's errors interface: `expectExceptionalResult(OrderErrors.notPaid)` | `/docs/sdk/essentials/example-app` |
| A business rule | One test that expects the error of that rule, and one in which the command passes. Every rule has them | `/docs/sdk/manuals/assert-legal` |
| A JSON file that differs from another in a few fields | `"@extends": "/ordering/place-order.json"` and only those fields | `/docs/sdk/manuals/test-json` |
| Test over time | `atFixedTime(...)`, `whenTimeElapses(...)`, `whenTimeAdvancesTo(...)` | `/docs/sdk/manuals/test-fixture` |
| Test as a specific user | The `...ByUser` variants, such as `whenCommandByUser(user, "/ordering/place-order.json")` | `/docs/sdk/manuals/test-fixture` |
| Stand in for an external HTTP service | A handler class in the fixture with `@HandlePost("https://...")` | `/docs/sdk/manuals/web-requests` |

## In every application: do not write your own

Every application needs these. Use what Fluxzero provides instead of a utility, wrapper or convention of your own.

| Need | Use | Reference |
| --- | --- | --- |
| Where a class goes | One package per domain: payloads, typed IDs and errors in `<domain>.api`, Models in `<domain>.api.model`, handlers and endpoints in `<domain>` | `/docs/sdk/essentials/example-app` |
| A type for identifiers | A class that extends `Id<T>`, such as `OrderId extends Id<Order>` | `/docs/sdk/manuals/ids` |
| A new unique identifier | `Fluxzero.generateId(OrderId.class)` where the command is created | `/docs/sdk/manuals/ids` |
| The current time | `Fluxzero.currentTime()`, or an `Instant` parameter for the time of the message | `/docs/sdk/manuals/parameters` |
| Configuration values and secrets | `ApplicationProperties.getProperty(...)` and `requireProperty(...)` | `/docs/sdk/manuals/configuration` |
| Convert objects to and from JSON | `JsonUtils` | `/docs/sdk/manuals/json-utils` |
| Money and other exact decimal values | `Decimal` | `/docs/sdk/manuals/decimal` |
| Change or delete Models when their number is not fixed, such as all shipments of an order | An `@Apply` that returns a collection of Models, or of deleted Graphs | `/docs/sdk/deep-dives/apply` |
| Two commands that decide on the same state at the same time | Nothing; the later one is evaluated again on the new state | `/docs/sdk/deep-dives/concurrent-commands` |
| Common formats without a custom validator | `@Length`, `@Range`, `@URL`, `@UUID`, `@UniqueElements` from the SDK | `/docs/sdk/manuals/constraints` |
| An error that the caller is allowed to see | A `FunctionalException`, such as `IllegalCommandException` | `/docs/sdk/manuals/errors` |
| The errors of a domain | One interface per domain with each error as a constant, such as `OrderErrors.notPaid`; a static method when the message needs a value. Rules throw them and tests expect them | `/docs/sdk/essentials/example-app` |

## Less common: only when a requirement asks for it

Not part of the standard. Do not reach for these by default, and do not build your own version when a requirement
does ask for one.

| Need | Use | Reference |
| --- | --- | --- |
| **Domain modelling** | | |
| A second identifier that also finds the Model | `@Alias` on the field | `/docs/sdk/manuals/ids` |
| A child that must have a live parent, a maximum number of children, or a parent that cannot be deleted while children exist | `required`, `maxChildren`, `preventParentDeletion` on `@Parent` | `/docs/sdk/manuals/parent` |
| A child that survives the deletion of its parent | `@Parent(deleteOnParentDeletion = false)`; by default deleting a parent deletes its children | `/docs/sdk/manuals/parent` |
| A rule about the state after the command, such as a limit | `@AssertLegal(afterHandler = true)` | `/docs/sdk/deep-dives/assert-legal` |
| A rule that belongs to a value inside several commands | `@AssertLegal` on that field of the command; the rules are `@AssertLegal` methods in the class of the value | `/docs/sdk/deep-dives/assert-legal` |
| A rule on something that the command selects from the Model, such as one order line | An `@AssertLegal` method that returns that object; the `@AssertLegal` methods of the returned object are then checked | `/docs/sdk/deep-dives/assert-legal` |
| Replace, correct or split a command before it is applied | `@InterceptApply` in the command | `/docs/sdk/manuals/intercept-apply` |
| A field in the nested document from `Fluxzero.loadGraph` that is derived from a parent or child | `@GraphProperty` on a method of the Model | `/docs/sdk/deep-dives/graph` |
| Earlier states of a Model and its relations | `Graph.revisions()`, `previous()` and `Fluxzero.loadGraphAt(...)` | `/docs/sdk/manuals/graph-history` |
| **Sending and handling messages** | | |
| Send a command without waiting for it | `Fluxzero.sendAndForgetCommand(...)` | `/docs/sdk/manuals/sending` |
| Handle all messages about the same thing in order | `@RoutingKey` on the property that identifies it; Model commands do this automatically | `/docs/sdk/manuals/routing-key` |
| A handler whose result comes later | Return a `CompletableFuture` | `/docs/sdk/deep-dives/handlers` |
| Observe a command or query without answering it | `passive = true` on the handler annotation | `/docs/sdk/deep-dives/handlers` |
| A message that may only be handled inside this application | `@LocalOnly` on the payload | `/docs/sdk/manuals/local-handling` |
| Handle in the thread that sends, without the message log | `@LocalHandler` on a handler class, method or package | `/docs/sdk/manuals/local-handling` |
| Handle a self-handling payload through the message log instead of locally | `@TrackSelf` on the payload | `/docs/sdk/manuals/local-handling` |
| Get the message that caused the current one | A `@Trigger` parameter | `/docs/sdk/manuals/errors` |
| Publish to and handle from a message log of your own | `Fluxzero.get().customGateway(topic)`, `@HandleCustom` | `/docs/sdk/manuals/custom-topics` |
| The same behavior around every handler or every sent message | `HandlerInterceptor`, `DispatchInterceptor` | `/docs/sdk/manuals/interceptors` |
| A custom type as handler parameter | `ParameterResolver` | `/docs/sdk/manuals/parameters` |
| Remember a computed value for a while | `Fluxzero.memoizeIfAbsent(key, k -> ..., lifespan)` | `/docs/sdk/manuals/memoize` |
| Trace which message caused which | Automatic; read it with `Fluxzero.currentCorrelationData()` | `/docs/sdk/manuals/parameters` |
| **Search** | | |
| Find roots by the content of their children | `Fluxzero.searchGraph(Root.class)` | `/docs/sdk/manuals/search` |
| Keep a field out of the index | `@SearchExclude`; `@SearchInclude` to bring one back | `/docs/sdk/deep-dives/search` |
| Store a searchable document that is not a Model or stateful handler | `Fluxzero.prepareIndex(...)` | `/docs/sdk/manuals/documents` |
| Give stored documents the new shape of their class | A higher `@Revision`, and a `@HandleDocument` that returns the document | `/docs/sdk/guides/migrate-document-collection` |
| Let old documents of a collection of your own disappear | `@Searchable(retention = "P90D")` | `/docs/sdk/deep-dives/documents` |
| **Web** | | |
| Values from headers, cookies, forms or part of the body | `@HeaderParam`, `@CookieParam`, `@FormParam`, `@BodyParam` | `/docs/sdk/deep-dives/web` |
| Serve a frontend or other static files | `@ServeStatic` | `/docs/sdk/manuals/serve-static` |
| OpenAPI documentation for endpoints | `@ApiDoc` | `/docs/sdk/manuals/api-doc` |
| **Data protection and versioning** | | |
| Keep a sensitive value out of the message log | `@ProtectData` on the field; `@DropProtectedData` on the handler that uses it last | `/docs/sdk/manuals/protected-data` |
| Give a client outside the application the older shape that it expects | `@Downcast` and `Fluxzero.downcast(value, revision)` | `/docs/sdk/deep-dives/downcasting` |
| Rename a stored class and change its shape, split an event, or drop it | `@Upcast` with `Data<ObjectNode>`, `Stream<Data<JsonNode>>` or `void` | `/docs/sdk/guides/upcast-stored-data` |
| A secret in a properties file | A value that starts with `encrypted`; `ApplicationProperties` decrypts it | `/docs/sdk/manuals/configuration` |
| **Metrics** | | |
| Application metrics | `Fluxzero.publishMetrics(...)` | `/docs/sdk/manuals/metrics` |
| Timing and counts of handlers, searches and commits | Automatic; handle them with `@HandleMetrics` | `/docs/sdk/manuals/metrics` |
| **Testing** | | |
| Test with each consumer in its own thread, as the application runs | `TestFixture.createAsync()` | `/docs/sdk/deep-dives/test-fixture` |
| Test an upcaster | `whenUpcasting(...)` | `/docs/sdk/manuals/versioning` |

## Do not

| Do not | Instead |
| --- | --- |
| Put a list of child objects in a Model, or keep adding state to one root Model | A separate `@Model` per child with a `@Parent`; a nested view comes from `Graph<T>` |
| Put `@HandleCommand` inside a command that another application could handle or that belongs in the audit trail | `@HandleCommand` in a handler class; a self-handling command is handled locally and is not logged unless it has `@TrackSelf` |
| Write a `@HandleCommand` that loads a Model and applies the command | Put `@Apply` in the command; it is handled automatically |
| Load, search, send a query, call services, read the clock or generate IDs inside `@Apply`, or do expensive work there | Pass the value in the command or take it from an injected Model, sender ID or `Instant`; `@Apply` runs again each time the Model is rebuilt from its events |
| Check business rules in an endpoint or handler | `@AssertLegal` in the command |
| Put several business rules in one `@AssertLegal` method | One method per rule, each with its own error |
| Write an `@AssertLegal` that checks whether the Model exists | Nothing; `@Apply` checks it |
| Write assertion utilities or helper classes for rules | A rule that commands share goes on the Model as `@AssertLegal` |
| Write a utility, service or repository class that fetches or computes data | A query |
| Call `Fluxzero.schedule` or `cancelSchedule` for work a Model owns | `@Deadline` on the Model |
| Put the sender's user ID in a command or query | A `UserId` parameter |
| Inject `Sender` in `@Apply` | A `UserId` parameter; pass anything else in the command |
| Inject a bean or service into a handler or payload | Send a query or command; a call to an external API is a self-handling command or query |
| Add `@TrackSelf` or `@LocalHandler` to a self-handling payload by default, or `@Consumer` to the payload instead of a handler class | Leave the payload without them; it is handled locally until it must go through the message log |
| Fetch everything and filter, sort or count in Java | Put the constraints in `Fluxzero.search` |
| Use `@Stateful` for business facts | A `@Model` |
| Give a Model and its commands a separate field for every piece of descriptive data | One details value, such as `OrderDetails` |
| Use `@Aggregate` for new state | `@Model`; `@Aggregate` is legacy |
| Use `Instant.now()` | `Fluxzero.currentTime()` |
| Mock Fluxzero with Mockito | `TestFixture` |
| Check the stored state of a Model in a test, for example with `Fluxzero.loadModel` | Expect what a caller can observe: the events, the result of a query or the response of an endpoint |
| Build commands, events or expected results with constructors in a test | A JSON file; only a query uses its constructor. A guide may use constructors to keep an example short |
| Keep a list of handled messages to survive a repeat | A rule in the command or a key for the other party; see `/docs/sdk/manuals/handlers` |
| Build a technical construct of your own, such as idempotency handling, a workflow engine, a retry mechanism or a cache | Keep it simple: the nearest standard construct, and an issue in the SDK repository for what is missing |

## Guides

| Task | Article |
| --- | --- |
| **Project** | |
| Start a project | `/docs/sdk/guides/start-a-project` |
| Run and test locally | `/docs/sdk/guides/run-and-test-locally` |
| Check or repair the build | `/docs/sdk/manuals/maven`, `/docs/sdk/manuals/gradle` |
| Sign in users | `/docs/sdk/guides/sign-in-users` |
| **Messaging** | |
| Send messages | `/docs/sdk/manuals/sending` |
| Handle messages | `/docs/sdk/manuals/handlers` |
| Call an external API | `/docs/sdk/manuals/web-requests` |
| Receive webhooks | `/docs/sdk/guides/receive-webhooks` |
| Send updates over WebSocket | `/docs/sdk/manuals/websocket` |
| Use a message log of your own | `/docs/sdk/manuals/custom-topics` |
| Let a new handler process existing messages, or replay an existing handler | `/docs/sdk/manuals/consumers` |
| Repair earlier failures within a fixed range | `/docs/sdk/guides/repair-failed-messages` |
| Choose what happens when a handler fails | `/docs/sdk/manuals/consumers` |
| Split a consumer, or merge two consumers | `/docs/sdk/guides/move-handler-between-consumers` |
| Handle the past again while new messages go on | `/docs/sdk/guides/replay-while-live` |
| Intercept messages | `/docs/sdk/manuals/interceptors` |
| Add a custom handler parameter | `/docs/sdk/manuals/parameters` |
| Publish and handle metrics | `/docs/sdk/manuals/metrics` |
| Use correlation data | `/docs/sdk/manuals/parameters` |
| **Scheduling** | |
| Schedule and cancel a deadline | `/docs/sdk/guides/schedule-and-cancel-deadline` |
| **Modelling and persistence** | |
| Model with Graphs | `/docs/sdk/manuals/graph` |
| Choose between an event-sourced and a document-based Model | `/docs/sdk/manuals/model` |
| Check and change several Models atomically | `/docs/sdk/manuals/apply` |
| React to a Model change with its state before and after | `/docs/sdk/manuals/graph-history` |
| Look at earlier states of a Graph | `/docs/sdk/manuals/graph-history` |
| Choose a Model or Graph search | `/docs/sdk/manuals/search` |
| Build a view with a stateful handler | `/docs/sdk/manuals/stateful` |
| Connect domains with a stateful handler | `/docs/sdk/manuals/stateful` |
| Wait for the answer of an outside system | `/docs/sdk/manuals/stateful` |
| Migrate document collections | `/docs/sdk/guides/migrate-document-collection` |
| **Users and data** | |
| Set up users and the user provider | `/docs/sdk/manuals/users` |
| Set up roles | `/docs/sdk/manuals/authorization` |
| Filter content per user | `/docs/sdk/manuals/filter-content` |
| Keep personal data out of the message log | `/docs/sdk/manuals/protected-data` |
| Erase a Model and its personal data | `/docs/sdk/guides/erase-personal-data` |
| Upcast stored data | `/docs/sdk/guides/upcast-stored-data` |
| **Testing** | |
| Test handlers | `/docs/sdk/manuals/test-fixture` |
| Test web endpoints | `/docs/sdk/manuals/web` |
