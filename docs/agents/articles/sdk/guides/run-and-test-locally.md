# Run and test locally

This guide shows how to run a Fluxzero application on your own machine and get the result of every change. No cloud
account is needed.

If there is no project yet, first follow `/docs/sdk/guides/start-a-project`.

## 1. Start the environment

A coding agent calls the tool `start_dev` of the `fluxzero-dev` server, and then `get_status` until the environment is
ready. A person runs:

```bash
fz dev
```

From now on the environment builds, tests and restarts the application. Do not do that yourself next to it.

If the environment cannot be used, see `/docs/sdk/manuals/local-environment`.

## 2. Load data

List the commands that must run at every start in `.fluxzero/dev.yaml`. Use the JSON files of the tests; see
`/docs/sdk/manuals/test-json`.

```yaml
commands:
  - src/test/resources/user/create-user.json
  - src/test/resources/orders/*.json
```

## 3. Make a change and wait for the result

1. Call `get_status` and keep its cursor.
2. Make one change, with its test; see `/docs/sdk/manuals/test-fixture`.
3. Call `wait_for_change` with that cursor until the compile, the restart and the tests are done.
4. If something failed, call `get_active_problems`, repair it and go back to step 1.

## 4. Look at the running application

Open the address that the environment reports and sign in. If the result is not what you expect, look it up before you
change anything:

1. Find the request or message with `search_audit_trail`.
2. Follow it with `get_trace`.
3. Read what the application logged with `search_application_logs`.

The other tools are in `/docs/sdk/manuals/local-environment`.

## See also

- `/docs/sdk/manuals/local-environment`: which tests run, all tools, profiles and settings.
- `/docs/sdk/guides/sign-in-users`: signing in.
