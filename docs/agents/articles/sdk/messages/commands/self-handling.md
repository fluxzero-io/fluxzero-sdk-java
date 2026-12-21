# Local commands for external operations

Put an external HTTP operation in a named command with `@HandleCommand` inside the payload. A caller sends that
command and receives its result; it does not inject a gateway service. Use `/docs/sdk/manuals/web-requests` for the
standard implementation and `/docs/sdk/web/outbound-requests` for transport details.

A payload handler without `@TrackSelf` runs in the sending process and bypasses the command log. Its outgoing HTTP
request still has the web gateway's own audit and retry behavior. Call an external write from a post-commit event
handler when it must follow a successful Model transition. An HTTP effect is not part of the Model transaction.

Model commands need only their `@Apply` methods. Do not add a self-handler that loads a Model and calls
`assertAndApply` merely to forward the same command.

## A command that must cross an application boundary

Use an ordinary handler class with `@HandleCommand` when the operation itself must be in the command log or be
handled by another application; see `/docs/sdk/manuals/handlers`. Give that class a named `@Consumer` when it needs
its own tracking position or retry policy.

`@TrackSelf` exists for an intentionally tracked payload handler. It changes delivery, replay and timeout behavior;
it is not needed to make an ordinary local integration work. In Spring, a tracked payload type must be in the
scan/registration scope. Outside Spring, register the type explicitly. It is not an injectable Spring bean.
Read `/docs/sdk/manuals/local-handling` before changing that boundary.

## Test the boundary you chose

Drive the command from a JSON fixture. For an HTTP operation, register the remote endpoint stub and assert the
outgoing request and its mapped result. Do not register every local payload class just to dispatch it: the SDK
finds its handler from the payload, and broad explicit registration can match unrelated messages.

`TestFixture.create()` proves local dispatch. Use `createAsync()` when claiming tracked delivery, with the actual
production payload and handler. Fixture discovery does not prove that Spring scans the production package; check
that registration separately. Do not add `@TrackSelf` or a custom consumer merely to make a fixture pass.
