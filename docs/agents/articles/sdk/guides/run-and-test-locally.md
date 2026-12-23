# Run and test locally

This guide shows how to run a Fluxzero application on your own machine and get feedback on every change. Use it
while building. No cloud account is needed.

The local environment is one program that compiles the code, runs the application with Fluxzero and a sign-in
service, and runs the tests that a change affects.

## 1. Start the environment

A coding agent with the Fluxzero plugin calls the tool `start_dev` of the `fluxzero-dev` server, without
arguments. It starts the environment in the background, or uses the one that already runs. While it reports that
it is starting, call `get_status` until it is ready. A person runs:

```bash
fz dev
```

That keeps the environment in the terminal and stops it when the terminal closes. `./mvnw fluxzero:dev` and
`./gradlew fluxzeroDev` do the same from the build. The environment chooses a free port and reports the address of
the application.

The tools of the environment change apart from the SDK. `get_workflow` gives the steps of the installed version;
follow it where it differs from this page.

## 2. Let the environment do the work

While it runs, it is the only one that builds, tests and starts the application. Do not also run `./mvnw test`,
`./gradlew test`, the main class, a second `fz dev` or a command that follows a log. They compete for ports and
build locks, and then it is unclear which run belongs to which change.

## 3. Make a change and wait for the result

1. Call `get_status` and keep its cursor.
2. Make one change.
3. Call `wait_for_change` with that cursor until the compile, the restart and the tests of this change are done.
4. A failure is in `get_active_problems`; `get_logs` gives more detail for one source.

A result from before the change says nothing about the change. Wait for a test result that comes after the cursor
of step 1.

## 4. Which tests run

| Change | Tests that run |
| --- | --- |
| A test class | That class |
| Application code | The tests that used the changed handlers, payloads or endpoints before |
| Application code without such a record | All tests of the module |
| A build file or a broad resource | All tests of the module |
| Only the frontend | None; the frontend reloads |

The environment runs the tests. Writing a test for new behavior stays the work of the author; see
`/docs/sdk/manuals/test-fixture`.

## 5. Start with data: startup commands

An empty application shows little. List the commands that must run at every start under `commands` in
`.fluxzero/dev.yaml`. They are the same JSON files that the tests use, see `/docs/sdk/manuals/test-json`, so the
data of a test is also the data of the local application.

```yaml
commands:
  - src/test/resources/user/create-user.json
  - src/test/resources/orders/*.json
  - src/test/resources/orders/pay-order.json:
      user: alice
```

- The commands run once for each start of the local Fluxzero, in this order; a pattern adds its files by name.
- A command is sent by the system user, unless it names a `user`.
- Use this instead of a class that sends commands when the application starts. The result of each command is on
  the Startup page of Devboard and in `get_test_status`.
- After a change of the list, check that the commands ran and that the data is in the application.

## 6. Look at the running application

| Need | Use |
| --- | --- |
| Show the application to the user | Devboard, the page of the environment; `get_workflow` with topic `preview` says how to find its address |
| A command, event or web request that was handled | `search_audit_trail`, then `get_trace` and `get_message` |
| What the application logged | `search_application_logs`; `get_logs` is the log of the build and the processes |
| An error that was recorded | `list_issues` and `get_issue`; `resolve_issue` after the fix is verified |
| What is stored | `list_document_collections` and `search_documents` |
| How much is handled, and how fast | `get_insights` |

Use these before asking the user for a log or a screenshot. An empty result is not proof that all went well: the
record can be behind, and it only covers the last hour unless a period is given.

## 7. More than one way to run: profiles

A profile is a complete set of settings with a name: which applications start, which frontend, which environment.

```yaml
defaultProfile: app
profiles:
  app:
    apps: [app]
  worker:
    apps: [worker-local]
    environment: local
```

`fz dev --profile worker` starts that profile. Use profiles when a project has several applications or frontends
that do not always run together. A project with one application needs none.

`.fluxzero/dev.yaml` also holds the rest of the local setup. `fz dev config` prints every key with an example.

| Need | Key |
| --- | --- |
| A frontend with its own dev server | `frontend`, with its `command` and `directory` |
| A path next to `/api` that goes to the application, such as `/webhooks` | `backendPaths` |
| A service the application needs, such as a mail catcher or a webhook listener | `services` |
| Environment variables or secrets for one application | `applicationConfig` |
| A fixed port | `port`; without it the port is chosen at the start |

## Test it

Open the address that the environment reports. `/api/me` answers 401 until a user signs in; see
`/docs/sdk/guides/sign-in-users`.

## Keep in mind

- **Settings are committed, state is not.** `.fluxzero/dev.yaml` belongs to the project. The folder
  `.fluxzero/dev/` holds the state of one session and is not committed.
- **A failed start keeps the old application.** After a compile error the last working application keeps
  answering, so an address that responds does not prove that the change is loaded.
- **Do not run tests yourself.** The environment chooses the tests and when they run. Do not run a test again to
  get a fresh result, and do not run the whole suite after a change; the build server of the project runs it.
- **Without the environment.** Only when it cannot be used, run the wrapper once, such as `./mvnw test`, and say
  that you did.
- **No `TestApp`.** Do not add a main class in the tests that starts a test server and a proxy; the environment
  replaces it.

## See also

- `/docs/sdk/guides/start-a-project`: make a project
- `/docs/sdk/manuals/test-fixture`: write tests
