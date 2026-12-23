# Start a project

This guide shows how to start a new Fluxzero application. Use it when there is no project yet. In an existing
project, go to `/docs/sdk/guides/run-and-test-locally`.

The Fluxzero CLI, `fz`, makes a starter project: the build, the wrappers, sign-in, users with a profile and a role,
and their tests. Most applications need all of that, so the starter is the base of the application and stays. Only
its web page is a placeholder.

## 1. Generate the starter

First make sure the CLI is the current release, because an older CLI makes a starter with an older SDK:

```bash
fz upgrade
```

Then run this in the empty folder of the project:

```bash
fz init --in-place --template flux-basic-java --name shop --package com.example.shop --build maven
```

| Option | Meaning |
| --- | --- |
| `--template` | `flux-basic-java` or `flux-basic-kotlin` |
| `--build` | `maven` or `gradle` |
| `--package` | The root package of the application |
| `--in-place` | Write into this folder; without it `fz` makes a child folder with the name of the project |
| `--git` | Also make a Git repository; leave it out inside an existing repository |

Give all four of `--template`, `--name`, `--package` and `--build`. `fz` asks for each one that is missing, and
that question fails when nobody can answer it. `fz init --help` lists the other options. Never run it over an
existing application.

## 2. Check the Java version

The project needs the Java version in `.java-version`, which is Java 25. `fz` itself runs without Java, so check it
before the first build:

```bash
./mvnw --version
```

Use `./gradlew --version` in a Gradle project. Install the missing JDK; do not lower the version in the project. Use
the wrappers of the project, not a Maven or Gradle of the machine.

## 3. What the starter gives you

| Part | What it is |
| --- | --- |
| `package-info.java` in the root package | `@RegisterType`, `@ApiDoc`, `@RequiresUser` and `@Path("/api")` for the whole application |
| `fluxzero.properties` | `fluxzero.defaults.version`, set to the day the project was made |
| `authentication` package | Sign-in, the `Sender` and the roles; see `/docs/sdk/guides/sign-in-users` |
| `user` package | The users of the application: a profile and a role, with commands, a query and tests |
| `src/main/resources/static` | A placeholder web page; replace it, but keep its sign-in script |
| `App.java` | The Spring Boot main class |
| `.fluxzero/dev.yaml` | Settings of the local environment |
| `pom.xml` or `build.gradle.kts` | The build; see `/docs/sdk/manuals/maven` or `/docs/sdk/manuals/gradle` |

Keep `fluxzero.defaults.version` as it is. It fixes the standard behavior of the SDK for this application, also
after an upgrade of the SDK.

## 4. Build on the starter

Read `/docs/sdk/essentials`, then:

1. Keep the `authentication` and `user` packages and their tests. Change them where the application needs something
   else, for example another role or an extra field in the profile. Do not remove them and write users again.
2. Write the Models, commands and queries of the application in packages of their own, next to `user`; the layout
   is in `/docs/sdk/essentials/example-app`.
3. Replace the page in `src/main/resources/static` with the user interface of the application, and change the
   title in `package-info.java`. Keep what the page does for sign-in: the new page still loads `client.js`, sends
   the person to the login and uses `auth.fetch`. See `/docs/sdk/guides/sign-in-users`.

## Test it

Start the local environment, as in `/docs/sdk/guides/run-and-test-locally`. It compiles the project, runs the
tests of the starter and starts the application; all tests pass before any change. From then on it builds and
tests every change, so do not run the build yourself next to it.

Without the local environment, for example in CI, the same check is `./mvnw test` or `./gradlew test`.

## Keep in mind

- **The SDK version comes from the starter.** Keep it, and read the documentation of that version. Upgrade only
  when the task asks for it.
- **One build tool.** A project has Maven or Gradle, not both.

## See also

- `/docs/sdk/essentials`: what to use for what
- `/docs/sdk/guides/run-and-test-locally`: run and test the application
- `/docs/sdk/manuals/maven` and `/docs/sdk/manuals/gradle`: what the build must contain
