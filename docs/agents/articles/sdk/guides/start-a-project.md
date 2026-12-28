# Start a project

This guide shows how to start a new Fluxzero application from the starter project.

If there is a project already, go to `/docs/sdk/guides/run-and-test-locally`.

## 1. Generate the starter

Update the CLI, and then run `fz init` in the empty folder of the project:

```bash
fz upgrade
```

```bash
fz init --in-place --template flux-basic-java --name shop --package com.example.shop --build maven
```

Give all four of `--template`, `--name`, `--package` and `--build`; otherwise `fz` asks for them. For Kotlin use
`flux-basic-kotlin`, for Gradle `--build gradle`. `fz init --help` lists the other options.

## 2. Check the Java version

```bash
./mvnw --version
```

In a Gradle project run `./gradlew --version`. If it is not the version in `.java-version`, install that JDK. Do not
lower the version in the project.

## 3. Run the starter

Start the local environment as in `/docs/sdk/guides/run-and-test-locally`. All tests must pass before you change
anything.

## 4. Build the application on it

1. Read `/docs/sdk/essentials`.
2. Keep the packages `authentication` and `user` with their tests. Change them where the application needs something
   else, such as another role or an extra field in the profile; see `/docs/sdk/manuals/users`.
3. Write the Models, commands and queries in packages of their own, next to `user`; see
   `/docs/sdk/essentials/example-app` for the layout.
4. Replace the page in `src/main/resources/static`, but keep its calls for signing in; see
   `/docs/sdk/guides/sign-in-users`.
5. Change the title in the `package-info.java` of the root package.

Leave `fluxzero.defaults.version` in `fluxzero.properties` and the version of the SDK as they are.

## See also

- `/docs/sdk/essentials`: which construct to use for what.
- `/docs/sdk/manuals/maven` and `/docs/sdk/manuals/gradle`: what the build must contain.
