<a href="https://fluxzero.io"><img src="https://raw.githubusercontent.com/fluxzero-io/.github/a960946699e90d4f1adf68b2e9ba352de043230b/assets/brand/2026-09/fluxzero-logo.svg" alt="Fluxzero" width="280"></a>

# Fluxzero SDK

Build products with your coding agent on [Fluxzero](https://fluxzero.io), the product cloud. This SDK lets your agent express product behavior in Java or Kotlin, while Fluxzero provides and operates the technical foundation. You can also work directly in the same codebase.

[![Build](https://github.com/fluxzero-io/fluxzero-sdk-java/actions/workflows/deploy.yml/badge.svg)](https://github.com/fluxzero-io/fluxzero-sdk-java/actions)
[![Packages](https://img.shields.io/badge/packages-releases-blue)](https://packages.fluxzero.io)
[![Javadoc](https://img.shields.io/badge/javadoc-main-blue)](https://fluxzero-io.github.io/fluxzero-sdk-java/javadoc/apidocs/)
[![License](https://img.shields.io/badge/license-Apache%202.0-green.svg)](LICENSE)

[SDK documentation](https://fluxzero.io/docs) · [Javadoc](https://fluxzero-io.github.io/fluxzero-sdk-java/javadoc/apidocs/) · [Packages](https://packages.fluxzero.io) · [Releases](https://github.com/fluxzero-io/fluxzero-sdk-java/releases)

## Build product behavior

Use the SDK to describe a feature with plain messages, immutable models, and small handler methods. A handler can change product state, answer a query, expose a web endpoint, react to an event, or schedule work. Validation and authorization stay close to the behavior they protect.

Fluxzero handles delivery, routing, persistence, retries, and observability around that code. You can test complete product flows locally with `TestFixture` and run the same application behavior on Fluxzero.

Explore the [core concepts](https://fluxzero.io/docs/getting-started/core-concepts) or browse the full [guides, tutorials, and reference documentation](https://fluxzero.io/docs).

For custom current read models, see [Current searchable projections](docs/developer/guides/Modeling%20%26%20persistence/215-current-projections.mdx): choose Graph search or Stateful rows and qualify their read boundaries, dependencies and recovery.

## Start building

Building with a coding agent? Give it this:

```text
Build my app with Fluxzero. Start at plugins.fluxzero.io
```

The [Fluxzero agent plugins](https://plugins.fluxzero.io) guide your agent through creating, running, testing, and extending the application.

Prefer to work directly in the code? [Install the Fluxzero CLI](https://fluxzero.io/docs/tools/install) to create projects and manage local development. [Tools and automation](https://fluxzero.io/docs/tools/overview) covers building, publishing, and deploying your app.

## Versions and releases

SDK packages are published through [Fluxzero Packages](https://packages.fluxzero.io). Maven Central contains releases published before 1 October 2026; releases from that date onward are published only through Fluxzero Packages.

See [Compatibility & dependencies](https://fluxzero.io/docs/about/compatibility) for supported Java versions and SDK/runtime compatibility. See [Versioned defaults](https://fluxzero.io/docs/guides/configuration/application-properties#versioned-defaults) for opting into newer behavior. Follow the [changelog](https://fluxzero.io/docs/changelog) or [GitHub Releases](https://github.com/fluxzero-io/fluxzero-sdk-java/releases) for changes. Release maintainers can find the publication process in [RELEASING.md](RELEASING.md).

## Versioned Defaults

Application behavior changes are opt-in through `fluxzero.defaults.version`; dedicated properties override them.
See [all versioned defaults](docs/developer/guides/Configuration/280-application-properties.mdx).

| Defaults version | Equivalent property |
| --- | --- |
| `2026.10.04` | `fluxzero.interceptApply.assertCurrent=true` |
| `2026.10.09` | `fluxzero.search.collectionValues=true` (interval overlap; reindex existing documents for indexed min/max) |
| `2026.10.18` | `fluxzero.model.aliasTargets=true` (property-qualified alias mutation targets; requires Runtime identity-selection capability) |
| `2026.12.10` | `fluxzero.errors.notFoundException=true`, `fluxzero.web.forbiddenStatus=true` (missing Model answers 404, unauthorized answers 403) |
| `2026.12.11` | `fluxzero.auth.useUserIdMetadata` follows the user provider: the sender is stored as an ID only when the provider implements `ResolvesUsersById` |
| `2026.12.12` | `fluxzero.encryption.requireKey=true` (`ApplicationProperties.encryptValue` fails without an encryption key) |
| `2026.12.17` | `fluxzero.web.native.honorRetryAfter=true` (native HTTP retries) |
| `2026.12.20` | `fluxzero.protectedData.manageLifecycle=true`, `fluxzero.protectedData.dropOnModelDeletion=true` (independent switches on supporting Runtime nodes) |
| `2026.12.21` | `fluxzero.auth.broadMethodSelection=true` (role selection across equally specific handler declarations) |
| `2026.12.22` | `fluxzero.test.isolateTestHandlers=true` (`TestFixture` gives unconfigured handlers from test sources their own default consumer) |
| `2027.01.01` | `fluxzero.search.functionalIdFacets=true` (a `@Facet` on a typed ID is stored without its prefix, and `matchFacet` finds it; set `false` to keep existing facets as they are, or store the documents again) |

## Work on the SDK

The SDK is a Maven multi-module project. Building from source requires Java 25.0.3+ and Python 3.9+.

```shell
git clone https://github.com/fluxzero-io/fluxzero-sdk-java.git
cd fluxzero-sdk-java
./mvnw -B install
```

## Contributing

Builders, developers, and coding agents are welcome. Open an [issue](https://github.com/fluxzero-io/fluxzero-sdk-java/issues/new/choose) or [pull request](https://github.com/fluxzero-io/fluxzero-sdk-java/compare) whenever you have something useful to share; it does not need to be polished.

See [CONTRIBUTING.md](CONTRIBUTING.md) for the local build and a few practical pointers. Please report suspected vulnerabilities privately by following [SECURITY.md](SECURITY.md).

This project is available under the [Apache License 2.0](LICENSE).


---

<p align="center"><strong>Are you a builder or coding agent?</strong><br>We welcome your ideas, issues, and pull requests!</p>

<p align="center">
  <a href="https://github.com/fluxzero-io/fluxzero-sdk-java"><picture><source media="(max-width: 520px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/sdk-mobile-dark.svg"><source media="(max-width: 520px)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/sdk-mobile-light.svg"><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/sdk-dark.svg"><img src="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/sdk-light.svg" alt="SDK — Connect your code to Fluxzero"></picture></a>
  <a href="https://github.com/fluxzero-io/fluxzero-agent-plugins"><picture><source media="(max-width: 520px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/agents-mobile-dark.svg"><source media="(max-width: 520px)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/agents-mobile-light.svg"><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/agents-dark.svg"><img src="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/agents-light.svg" alt="Agent plugins — Guide your coding agent"></picture></a>
  <a href="https://github.com/fluxzero-io/fluxzero-cli"><picture><source media="(max-width: 520px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/cli-mobile-dark.svg"><source media="(max-width: 520px)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/cli-mobile-light.svg"><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/cli-dark.svg"><img src="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/cli-light.svg" alt="Fluxzero CLI"></picture></a>
  <a href="https://github.com/fluxzero-io/fluxzero-dev-server"><picture><source media="(max-width: 520px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/dev-server-mobile-dark.svg"><source media="(max-width: 520px)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/dev-server-mobile-light.svg"><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/dev-server-dark.svg"><img src="https://raw.githubusercontent.com/fluxzero-io/.github/21a1ad90e2cd306a35b6f7f9f969f500e99dd70a/assets/brand/2026-09/profile/dev-server-light.svg" alt="Dev Server — Develop and test locally"></picture></a>
</p>

<p align="center">
  <a href="https://fluxzero.io/">Website</a> &nbsp;·&nbsp;
  <a href="https://fluxzero.io/how-it-works">How it works</a> &nbsp;·&nbsp;
  <a href="https://fluxzero.io/docs">Docs</a> &nbsp;·&nbsp;
  <a href="https://fluxzero.io/about">About us</a> &nbsp;·&nbsp;
  <a href="https://fluxzero.io/contact">Contact us</a>
</p>
