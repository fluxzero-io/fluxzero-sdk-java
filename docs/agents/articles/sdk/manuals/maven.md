# Maven build

## Purpose

What the `pom.xml` of a Fluxzero application must contain. A project from `fz init` has all of it; use this page
to check or repair a build, or to add Fluxzero to an existing one.

## Build file

Versions of Fluxzero artifacts come from the BOM:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.fluxzero</groupId>
      <artifactId>fluxzero-bom</artifactId>
      <version>${fluxzero.version}</version>
      <scope>import</scope>
      <type>pom</type>
    </dependency>
  </dependencies>
</dependencyManagement>
```

The SDK, and its test classes for `TestFixture`:

```xml
<dependency>
  <groupId>io.fluxzero</groupId>
  <artifactId>sdk</artifactId>
</dependency>
<dependency>
  <groupId>io.fluxzero</groupId>
  <artifactId>sdk</artifactId>
  <classifier>tests</classifier>
  <scope>test</scope>
</dependency>
```

The compiler keeps parameter names and runs the annotation processor of the SDK:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-compiler-plugin</artifactId>
  <configuration>
    <release>25</release>
    <parameters>true</parameters>
    <annotationProcessorPaths>
      <path>
        <groupId>io.fluxzero</groupId>
        <artifactId>sdk</artifactId>
      </path>
    </annotationProcessorPaths>
  </configuration>
</plugin>
```

Fluxzero artifacts and plugins come from the Fluxzero repository:

```xml
<repositories>
  <repository>
    <id>fluxzero</id>
    <url>https://packages.fluxzero.io/maven</url>
  </repository>
</repositories>
<pluginRepositories>
  <pluginRepository>
    <id>fluxzero-plugins</id>
    <url>https://packages.fluxzero.io/maven</url>
  </pluginRepository>
</pluginRepositories>
```

| Need | Use |
| --- | --- |
| The local environment and publishing a package | The plugin `io.fluxzero.tools:fluxzero-maven-plugin`, as the starter has it |
| Sign-in | `io.fluxzero.idp:client-bff`, and `io.fluxzero.idp:test-support` for tests; their version is not in the BOM |
| Lombok | Add it to `annotationProcessorPaths` as well, before the SDK |
| Kotlin | `/docs/sdk/project-setup/kotlin` |

## Edge cases

- **Without the annotation processor.** The build passes, but Models and registered types are not found when the
  application runs.
- **Without `<parameters>`.** Names of parameters are lost, so `@PathParam` and other parameters without an
  explicit name cannot be filled.
- **The version of the IDP artifacts.** It has its own property, such as `fluxzero-idp.version`. Take a released
  version from `https://packages.fluxzero.io/maven/io/fluxzero/idp/client-bff/maven-metadata.xml`; do not guess it.
- **The version of the SDK.** Keep the one in the project. For a new one, take a released version from
  `https://packages.fluxzero.io/maven/io/fluxzero/fluxzero-bom/maven-metadata.xml`.

## Do not

| Do not | Use instead |
| --- | --- |
| Use a Maven of the machine | `./mvnw`; keep `mvnw`, `mvnw.cmd` and `.mvn/wrapper` in the project |
| Give a Fluxzero artifact its own version | The BOM |
| Add `test-server` or `proxy` and a main class in the tests to run locally | The local environment; see `/docs/sdk/guides/run-and-test-locally` |
| Put a token or password in the POM | Maven settings or environment variables |
| Ignore warnings about the model of the POM | Fix them; pin the version of every plugin you declare |

## More

A new project is in `/docs/sdk/guides/start-a-project`. Gradle is in `/docs/sdk/manuals/gradle`. Publishing a
package is in `/docs/cloud`.
