# Gradle build

## Purpose

What the `build.gradle.kts` of a Fluxzero application must contain. A project from `fz init --build gradle` has all
of it; use this page to check or repair a build, or to add Fluxzero to an existing one.

## Build file

```kotlin
plugins {
    java
    id("org.springframework.boot") version "<version>"
    id("io.fluxzero.tools.gradle.plugin") version "<version>"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    maven { url = uri("https://packages.fluxzero.io/maven") }
    mavenCentral()
}

dependencies {
    implementation(platform("io.fluxzero:fluxzero-bom:$fluxzeroVersion"))
    annotationProcessor(platform("io.fluxzero:fluxzero-bom:$fluxzeroVersion"))
    testImplementation(platform("io.fluxzero:fluxzero-bom:$fluxzeroVersion"))

    implementation("io.fluxzero:sdk")
    annotationProcessor("io.fluxzero:sdk")
    testImplementation("io.fluxzero:sdk") {
        artifact {
            classifier = "tests"
        }
    }
}

tasks.withType<JavaCompile> {
    options.compilerArgs.add("-parameters")
}

tasks.withType<Test> {
    useJUnitPlatform()
}
```

- The BOM gives the versions of Fluxzero artifacts. It is named three times, because the annotation processor and
  the tests resolve their dependencies apart from the application.
- `annotationProcessor("io.fluxzero:sdk")` runs the annotation processor of the SDK.
- The `tests` classifier holds `TestFixture`.
- The plugin repository must be known in `settings.gradle.kts` too:

```kotlin
pluginManagement {
    repositories {
        maven { url = uri("https://packages.fluxzero.io/maven") }
        mavenCentral()
        gradlePluginPortal()
    }
}
```

| Need | Use |
| --- | --- |
| The local environment and publishing a package | The plugin `io.fluxzero.tools.gradle.plugin`, at the root of the build |
| Sign-in | `implementation("io.fluxzero.idp:client-bff:$fluxzeroIdpVersion")` and `testImplementation("io.fluxzero.idp:test-support:$fluxzeroIdpVersion")` |
| Lombok | `compileOnly` and `annotationProcessor` for Lombok, and the same two for tests |
| Kotlin | `/docs/sdk/project-setup/kotlin` |

## Edge cases

- **Without the annotation processor.** The build passes, but Models and registered types are not found when the
  application runs.
- **Without the BOM for the annotation processor.** Gradle cannot find a version for `io.fluxzero:sdk` there, and
  the build fails.
- **Parameter names.** Spring Boot's plugin adds `-parameters` to the Java compiler; the lines above make it
  explicit for a build without that plugin. Without the names, `@PathParam` and other parameters without an
  explicit name cannot be filled.
- **The versions.** Keep the versions in the project. For a new one, take a released version from the Fluxzero
  repository; the IDP artifacts have their own version, apart from the BOM.

## Do not

| Do not | Use instead |
| --- | --- |
| Use a Gradle of the machine | `./gradlew` |
| Keep a `pom.xml` next to the Gradle build | One build tool |
| Add `mavenLocal()` | Only while developing the SDK or a plugin itself |
| Add a task that starts a test server to run locally | The local environment; see `/docs/sdk/guides/run-and-test-locally` |

## More

A new project is in `/docs/sdk/guides/start-a-project`. Maven is in `/docs/sdk/manuals/maven`.
