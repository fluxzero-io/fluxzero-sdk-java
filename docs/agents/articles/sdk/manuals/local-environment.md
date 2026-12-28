# Local environment

`fz dev`, the MCP server `fluxzero-dev`, `.fluxzero/dev.yaml`

## Purpose

The local environment is one program that compiles the code, runs the application with Fluxzero and a sign-in service,
and runs the tests that a change affects. The steps to work with it are in `/docs/sdk/guides/run-and-test-locally`.

| Start it with | Use |
| --- | --- |
| `start_dev` of the `fluxzero-dev` server | A coding agent; it starts in the background, or uses the one that already runs |
| `fz dev` | A person; it stops when the terminal closes |
| `./mvnw fluxzero:dev`, `./gradlew fluxzeroDev` | The same, from the build |

The tools change apart from the SDK. `get_workflow` gives the steps of the installed version; follow it where it differs
from this page.

## Test selection

| Change | Tests that run |
| --- | --- |
| A test class | That class |
| Application code | The tests that used the changed handlers, payloads or endpoints before |
| Application code without such a record | All tests of the module |
| A build file or a broad resource | All tests of the module |
| Only the frontend | None; the frontend reloads |

## Tools

| Need | Use |
| --- | --- |
| The result of a change | `get_status` for a cursor, then `wait_for_change` with it |
| What failed | `get_active_problems`; `get_logs` for the log of the build and the processes |
| Show the application to the user | Devboard, the page of the environment; `get_workflow` with topic `preview` says how to find its address |
| A command, event or web request that was handled | `search_audit_trail`, then `get_trace` and `get_message` |
| What the application logged | `search_application_logs` |
| An error that was recorded | `list_issues` and `get_issue`; `resolve_issue` after the fix is verified |
| What is stored | `list_document_collections` and `search_documents` |
| How much is handled, and how fast | `get_insights` |

Use these before asking the user for a log or a screenshot.

## Startup commands

```yaml
commands:
  - src/test/resources/user/create-user.json
  - src/test/resources/orders/*.json
  - src/test/resources/orders/pay-order.json:
      user: alice
```

The commands run once for each start of the local Fluxzero, in this order; a pattern adds its files by name. A command
is sent by the system user, unless it names a `user`. The result of each command is in `get_test_status` and on the
Startup page of Devboard.

## Settings

`.fluxzero/dev.yaml` holds the local setup. `fz dev config` prints every key with an example.

| Need | Key |
| --- | --- |
| Commands at every start | `commands` |
| A frontend with its own dev server | `frontend`, with its `command` and `directory` |
| A path next to `/api` that goes to the application, such as `/webhooks` | `backendPaths` |
| A service the application needs, such as a mail catcher or a webhook listener | `services` |
| Environment variables or secrets for one application | `applicationConfig` |
| A fixed port | `port`; without it the port is chosen at the start |
| Another set of applications that starts together | `profiles` |

```yaml
defaultProfile: app
profiles:
  app:
    apps: [app]
  worker:
    apps: [worker-local]
    environment: local
```

`fz dev --profile worker` starts that profile. A project with one application needs none.

## Edge cases

- **A failed start keeps the old application.** After a compile error the last working application keeps answering, so
  an address that responds does not prove that the change is loaded.
- **A result from before the change** says nothing about the change. Wait for a test result after the cursor.
- **An empty search is no proof that all went well.** The record can be behind, and it covers the last hour unless a
  period is given.
- **What is committed.** `.fluxzero/dev.yaml` belongs to the project. The folder `.fluxzero/dev/` holds the state of one
  session and is not committed.
- **Without the environment.** Only when it cannot be used, run `./mvnw test` or `./gradlew test` once, and say that you
  did.

## Do not

| Do not | Use instead |
| --- | --- |
| Run `./mvnw test`, the main class or a second `fz dev` next to the environment | The environment; they compete for ports and build locks |
| Run a test again to get a fresh result, or the whole suite after a change | `wait_for_change`; the build server runs the whole suite |
| Send commands from a class when the application starts | `commands` in `.fluxzero/dev.yaml` |
| Add a main class in the tests that starts a test server and a proxy | The environment |

## More

Writing tests is in `/docs/sdk/manuals/test-fixture`, the JSON files in `/docs/sdk/manuals/test-json`.
