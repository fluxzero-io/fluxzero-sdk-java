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

## Test it

Open the address that the environment reports. `/api/me` answers 401 until a user signs in; see
`/docs/sdk/guides/sign-in-users`.

## Keep in mind

- **Settings.** Choices for the whole project are in `.fluxzero/dev.yaml`; `fz dev config` prints every key of the
  installed version. The folder `.fluxzero/dev/` holds the state of one session and is not committed.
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
