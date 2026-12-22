# Start a project

This guide shows how to start a new Fluxzero application. Use it when there is no project yet. In an existing
project, go to `/docs/sdk/guides/run-and-test-locally`.

The Fluxzero CLI, `fz`, makes a complete starter project: the build, the wrappers, sign-in, a small example and its
tests. Start from it instead of writing those files by hand, then replace the example with the application.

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

`fz init --help` lists the other options. Never run it over an existing application.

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
| `user` package | An example: a user profile with commands, a query, an endpoint and tests |
| `App.java` | The Spring Boot main class |
| `.fluxzero/dev.yaml` | Settings of the local environment |
| `pom.xml` or `build.gradle.kts` | The build; see `/docs/sdk/manuals/maven` or `/docs/sdk/manuals/gradle` |

Keep `fluxzero.defaults.version` as it is. It fixes the standard behavior of the SDK for this application, also
after an upgrade of the SDK.

## 4. Replace the example

The starter is not the application. Read `/docs/sdk/essentials`, then:

1. Write the first Models, commands and queries of the application in packages of their own; the layout is in
   `/docs/sdk/essentials/example-app`.
2. Keep the `authentication` package when users sign in, and adapt it to the users of the application.
3. Remove the `user` example and its tests when the application does not use them, and change the title in
   `package-info.java`.

## Test it

```bash
./mvnw test
```

The tests of the starter pass before any change. After that, run and test with the local environment; see
`/docs/sdk/guides/run-and-test-locally`.

## Keep in mind

- **The SDK version comes from the starter.** Keep it, and read the documentation of that version. Upgrade only
  when the task asks for it.
- **One build tool.** A project has Maven or Gradle, not both.

## See also

- `/docs/sdk/essentials`: what to use for what
- `/docs/sdk/guides/run-and-test-locally`: run and test the application
- `/docs/sdk/manuals/maven` and `/docs/sdk/manuals/gradle`: what the build must contain
