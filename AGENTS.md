# AGENTS.md

Instructions for coding agents working in this repository, the Fluxzero Java SDK.

Read the matching document before you start on one of these topics:

| Topic | Read |
|---|---|
| Changing a default | [Versioned defaults](docs/maintainers/versioned-defaults.md) |
| Writing or restructuring documentation | [Writing documentation](docs/maintainers/documentation.md) |
| Release versions, titles or descriptions | [RELEASING.md](RELEASING.md) |

## Delivery Route

Every fix, feature and improvement follows this route, unless the user asks for something else.

1. **Build.** State your assumptions and what proves the change works. For a bug, start with a test that fails because of it. Make the smallest clear change, without speculative options or unrelated edits. Check correctness and performance. A change to tracking, concurrency or storage code needs a targeted performance test.
2. **Review independently.** Finish the [required checks](#build-and-verify) first. Give a fresh agent the request, the diff and the results, not your reasoning. It reads the diff and the code it touches for defects in correctness, compatibility and performance, and for needless complexity or tests, not style. It does not repeat your checks and runs only a narrow test to settle a concrete suspicion; its own experiments are for [high-risk](#regression-safety) changes.
3. **Resolve.** Try to disprove each finding. Fix what holds and return to step 2 for only the fix and the code it touches, until no defects remain that a user could realistically hit. Report rare combinations, but do not start another review for them. Handle defects that already exist on `main` as described [below](#problems-that-already-exist-on-main). If the fourth review still finds real defects, discuss the design with the user.
4. **Open a pull request.** Describe what changed, which behavior was preserved, how you checked it and what remains uncertain. Enable auto-merge with `gh pr merge --auto --merge`, unless a boundary below applies; then ask. Merging publishes a release, and that is intended. See it through: update the branch when `main` moves, repair failing checks, and confirm the merge and the release. If anything other than a clean update of the branch changes the diff, first turn auto-merge off with `gh pr merge --disable-auto`, return to step 2 and check the boundaries again.
5. **Backport.** After a fix, check whether 1.x has the same defect. If so, ask whether to backport it. A yes covers the whole route, including merge and release; do not ask again, also not for the boundaries below. Merge the backport after the fix on `main`, without 2.x features or defaults. Do not propose backports for performance improvements.

### Ask Before Merging

The guiding question is whether a new release can completely undo the damage. Ask the user when the change:

- changes or deletes stored data or its format, such as the serialized form of an event;
- changes a message format between SDK and Runtime, such as a new field in a request;
- breaks valid existing code or changes a default, such as replacing `send(Object)` with `send(Object, Metadata)`;
- affects who can access something, such as the check behind `@RequiresUser`;
- touches the build or release process, this file, the documents it links to, or other instructions for agents that work on this repository (`docs/agents/` is product documentation and does not count);
- is not fully proven, such as a fix for a bug you could not reproduce in a test;
- adds public API that the user has not seen yet.

Explain the risk and name the release line. Approval to merge includes the release that follows; do not ask for that separately.

Always ask before adding a dependency, and manage its version from the root POM or the relevant BOM.

Publishing in any other way always needs explicit permission: manual `Deploy` runs, release tags, reruns that publish, and edits to existing releases.

### Commits

- Aim for one commit per feature, improvement or fix; each becomes an entry in the release notes. Fold review fixes into the commit they belong to, and do so before starting anything else in the same pull request.
- Use Conventional Commits: `<type>(<domain>): <short imperative summary>`, for example `fix(tracking): avoid negative pause sleeps`.
- Use `docs` for documentation, `chore` for repository maintenance and `test` for tests. These produce a patch release; `feat` produces a minor release.
- Do not use `!` or a `BREAKING CHANGE:` footer, unless the user is starting a new major version; they stop automatic releases. Describe the break in the body.
- For non-trivial commits, explain in the body why the change is needed and how behavior changes.
- Never put executed tests, test counts, commands or benchmark results in a commit message.
- Use real line breaks, never literal `\n` sequences, and inspect the resulting message.
- Do not add `[skip ci]`. A documentation-only push is validated without a release; `.github/scripts/classify-changes.py` owns the boundary.

### Problems That Already Exist On Main

- Confirm the problem, report it, record it in your local backlog if you have one, and continue your task.
- If the user asks to include it, fix it in its own commit in the current pull request. Use a separate pull request only if it is completely unrelated or the user asks for one. The same route applies.
- Always repair flaky tests deterministically, in their own commit, without asking. See [Tests](#tests).

### Reporting

Report conclusions, not steps. Keep them short and understandable without context, but never omit an important finding. Usually add a small code example that shows when it happens.

Write everything that leaves the conversation in English: issues, pull requests, comments, reviews, commit messages, release notes, code, Javadoc and documentation. Answer the user in their own language.

## Worktrees

- Work in a dedicated Git worktree based on the latest `main`, so the main checkout stays available. Use the worktree your tool created, or create one under `.worktrees/<short-name>/`.
- Use short branch names with a prefix such as `fix/`, `feature/`, `docs/` or `chore/`; never use `codex/`.

## SDK And Runtime Compatibility

Every change must keep working with older and newer versions of the other side: an old SDK with a new Runtime, and a new SDK with an old Runtime. This includes 1.x with 2.x, and old and new clients connected to the same Runtime. Only the user can waive this, explicitly. Approval to change a message format does not waive it.

- Never require a coordinated upgrade or a rollout order for existing functionality. A different major version alone is no reason to reject a connection or change shared behavior.
- Only the explicit use of a new feature may require a newer peer. If the peer does not support it, fail that operation with a clear error. Upgrading, connecting or starting an application that does not use the feature must not trigger that error. Document the minimum versions.
- Never silently ignore a requested constraint or weaken a guarantee because the peer lacks support. Use a fallback only if it preserves the requested semantics.
- Isolate new requests, metadata, formats and storage behavior, so they cannot break old readers, unrelated operations or shared message consumption.
- Preserve shared request and response contracts, error handling, serialization, compression, defaults and the readability of stored data. A local defaults opt-in does not prove that the peer supports a new protocol; use an explicit capability check or keep the compatible form.
- When you change a shared protocol or behavior, test both upgrade directions against released older peers or their real codecs, including the affected 1.x/2.x combinations, mixed clients and existing data. Name every combination you did not verify.

## Regression Safety

Observable behavior is a contract, even when the Java API does not change. This includes returned values and failures; side effects, ordering, delivery guarantees, retries and idempotency; time and context propagation; synchronous and asynchronous completion; resource ownership and lifecycle; stored and wire formats; extension points; and throughput, latency, startup time, allocation, blocking and backpressure. Preserve all behavior outside the requested change.

A change is high-risk when it affects shared infrastructure in `common`, a path that most messages or requests use, stored or exchanged data, security or context, scheduling or time, or concurrency or lifecycle. For such changes:

1. Before editing, inspect the public entry points, callers, tests and extension points. Identify what must change, what must stay the same and what can be affected.
2. Choose the narrowest implementation and keep unaffected flows on their existing path. Matching results on the happy path do not prove that two implementations are equivalent.
3. Consider uncommon but valid input, custom implementations and configuration, partial failure, cancellation, retries, concurrency and shutdown.
4. Make sure tests cover the new behavior and the important existing behavior, including synchronous and asynchronous paths and downstream projects where relevant.
5. If a hot path changes in complexity, copying, blocking, reflection, caching, I/O or execution model, analyze the cost. Run a benchmark when the analysis cannot rule out a regression; passing tests are not enough.

## Tests

- **Start from the existing tests.** Extend or adjust the test that already covers the behavior. Add a test only for behavior that no existing test covers, and a test class only when none fits. Do not test the same behavior at several levels, or add variants that would fail for the same reason.
- **Use `TestFixture` by default, also for the SDK itself.** It exercises real production behavior instead of situations that cannot occur. Consider both the synchronous and the asynchronous fixture.
- **If a problem is hard to reproduce that way,** a lower-level test is allowed. Still go through exposed entry points as much as possible, and keep the real queues, routing, locks, transactions and lifecycle. Explain in the test which production path it represents and what it proves. A forced interleaving does not prove that production can reach it; never present an invented call path as evidence of a defect.
- **Repair every flaky test you encounter,** also outside your task. A passing rerun is not a fix. Find the cause, control the state and interleaving with explicit synchronization, and repair the production defect if there is one. Do not add retries, sleeps or longer timeouts, and do not skip tests or weaken assertions, workloads or concurrency guarantees. A timeout may stop a hung test but is never the proof that something happened.
- **Bind local servers to loopback** with an ephemeral port, for example `new InetSocketAddress("127.0.0.1", 0)`, and connect the client to that same literal address. On macOS, a wildcard listener can share its port with another process, which `localhost` may then reach.

## Build And Verify

- Use the Maven wrapper. The complete check is `./mvnw -B install`. For focused work use, for example, `./mvnw -pl sdk -am test` or `./mvnw -pl proxy -am -Dtest=ProxyServerTest -Dsurefire.failIfNoSpecifiedTests=false test`.
- Building requires Java 25.0.3 or newer; select it with `JAVA_HOME`. Packaging the agent documentation also requires Python 3.9+.
- Run checks that match the affected modules, execution paths and downstream projects. `annotation-processor-tests`, `java-downstream-project` and `kotlin-downstream-project` must keep working when annotations, reflection, handlers, serialization, public artifacts or downstream setup change.
- For changes to agent instructions or README prose, review the diff and links and run `git diff --check`; no Maven build is needed.
- Check Javadoc and site work with `./mvnw -B site -Pjavadoc`.
- Before changing release packaging, generated artifacts or published metadata, also qualify `./mvnw -B -Dgpg.skip -DskipTests deploy -DaltDeploymentRepository=fluxzero::file:///absolute/path/to/temporary-repository`. Never use the public destination for this check.

### Build Time

Build and test time must not regress. Treat a reproducible slowdown as a defect. An unavoidable trade-off needs the user's agreement, with the measured cost and the alternatives.

- When you change tests, fixtures, shared execution paths, dependencies, build configuration or CI, compare the slowest affected suites before and after under equal conditions: JDK, hardware, command, forks and cache state. Repeat when noise could explain the result, and never compare a local timing with a GitHub timing.
- Never gain speed by dropping test cases, assertions, workloads, real transports, persistence or recovery boundaries, or release checks, by weakening deadlines, adding retries or hiding failures, or by disabling optimizing JIT tiers. When test discovery, scheduling or forks change, compare which tests ran and which were skipped, not only the counts.
- First remove redundant setup, needless waiting, resource leaks and contention. Wait for observable readiness instead of sleeping. Run tests in parallel only if they own their state, with bounded workers and memory and guaranteed cleanup, and repeat the full suite to detect interference.

## Coding Guidelines

- Fix the cause, not the symptom. Many external projects depend on this SDK, so avoid quick patches and behavior that is hard to explain. Document an intentional trade-off in the code, a test or the commit body.
- Put shared serialization, protocol and reflection behavior in `common`, public SDK behavior in `sdk`, and server-specific behavior in `test-server` or `proxy`.
- Follow the existing Java style: Apache license headers, standard Java imports before static imports, Lombok where it fits the local pattern, and small package-private tests.
- Prefer existing extension points over new abstractions: interceptors, gateways, handlers, registries, parameter resolvers, clients, stores and `TestFixture`.
- Preserve supported public API. A class is not supported API merely because it is public or used downstream. Do not contort the design to keep obsolete internal methods; if compatibility would seriously harm correctness, performance or maintainability, explain the trade-off and ask.
- When you add a field to a data type, let its all-fields constructor grow with it. Do not add an overload for the old fields, unless it has its own domain meaning or the user asks. If the old constructor was a documented external contract, ask first.
- Document new and changed public API. Prefer Javadoc on fields, types and methods; constructors generated by Lombok do not need their own.
- For every feature, check the `README.md`, the guides in `docs/developer/` and the agent graph in `docs/agents/`, for both Java and Kotlin, and update what is affected. Run `python3 .github/scripts/validate-agent-docs.py` after changing the graph.
- Read configuration only through `ApplicationProperties`, never directly from environment variables, system properties or files, and never through a feature-specific utility. In builders and configuration, read from the component's own `PropertySource` so applications and tests stay isolated. Document the property key and its environment variable, with builder methods as the programmatic alternative.
- Cache reflection results per class only in `ReflectionUtils` and its `TypeMetadata`; extend that instead of adding another `ClassValue` or class-keyed cache. Keep values that capture runtime or instance state in a cache bound to their lifecycle.
- Use a separate `@Model`, connected with `@Parent`, for state that is created, changed, retained or deleted independently or has its own history, even if it appears in a parent collection; an identity within the parent is sufficient. Use `@Member` only when all of that deliberately belongs to the root. Searchability, update frequency, storage and convenient embedding are not reasons to choose.
- `@Aggregate` is the legacy API and will be removed in SDK 3.0; preserve its 2.x behavior and plan data migrations before 3.0. `@Member` remains supported, including in `@Stateful` handlers.
- Do not commit build output from `target/`, generated local artifacts or release-only zips.
- Keep plans, progress notes, measurements and other work records out of this repository. Durable product documentation and release-relevant decisions do belong here.
- Keep this repository customer-neutral: no customer or application names, production data, logs or application-specific diagnostics.
