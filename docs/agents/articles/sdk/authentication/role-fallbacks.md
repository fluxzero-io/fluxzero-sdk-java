# Negative roles and role-specific query results

`@ForbidsAnyRole` excludes a caller with any listed role. It is not an anonymous-access annotation. With its default
`throwIfUnauthorized = true` and a nonempty role list, a missing user yields `UnauthenticatedException`; a caller with a forbidden role yields
`UnauthorizedException`. An authenticated caller with no forbidden role, including a roleless caller, passes this
negative check. An empty role list allows authenticated callers and silently skips absent users, regardless of `throwIfUnauthorized`. Add a positive role requirement when roleless access is not allowed.

The attribute `throwIfUnauthorized` belongs on `@ForbidsAnyRole`/`@RequiresAnyRole`, not on `@HandleQuery`.
Keep the default throwing behavior for ordinary denial. With `false`, an ineligible handler is skipped for the
current user and other eligible handlers can respond. Silently making every candidate ineligible produces no response,
not a successful `null` result. This Java/Kotlin example assumes a configured `UserProvider` that resolves the authenticated caller:

```java
@Component
final class RestrictedRenderingEndpoint {
    @HandleQuery
    @ForbidsAnyRole("editor")
    String reader(RenderingChoice query) {
        return "read-only";
    }
}

record RenderingChoice() implements Request<String> {}
```

```kotlin
data object RenderingChoice : Request<String>

@Component
class RestrictedRenderingEndpoint {
    @HandleQuery
    @ForbidsAnyRole("editor")
    fun reader(query: RenderingChoice): String = "read-only"
}
```

## Choose one method for the sender

When multiple methods in the same class handle the same input with identical parameters, visibility
(public or non-public) and handler annotation, prefer an allowed method with its own restriction, then
an allowed fallback. The fallback inherits class and package policy unless it overrides it with
`@NoUserRequired`. Break ties by method name and then signature. If no applicable method has its own
restriction and the fallbacks share the same access policy, keep the ordinary match. The original denial
or silent skip stands when none qualify. A sender or role lookup exception takes precedence over a silent payload refusal.
An unresolved sender ID rules out all alternatives, including `@NoUserRequired` and `@ForbidsUser`.
Keep the payload policy separate. Never use a less specific handler, an overridden declaration, or a
separate consumer as a role fallback. Context such as `Metadata`, an explicit `@SenderId` or a
matching `@Trigger` cannot make a broader payload equally specific. Rank restricted registrations by
actual input bindings, including dynamic resolvers. Preserve ordinary ordering for unrestricted handlers.
HTTP alternatives may have different parameters for identical route sets with the same passive setting
and body policy, including eligible automatic HEAD responses. Keep static and instance methods separate and preserve local versus tracked delivery.

Prepared local queries check the dispatched user's roles on each invocation. Return `true` from
`UserProvider.requiresMessageBasedLocalResolution()` if the message can yield a different identity
or different permissions, even for the same user ID.

An authenticated handler receives the same `User` in its parameter and in `User.getCurrent()`, including
when an interceptor resumes with a message copy on another thread. In either selection mode, check the
effective policy on each associated member before the root runs. Check newly added members when they appear.

A decorator that needs the same invocation again should retain its matched invoker. An interceptor
that re-enters authentication must satisfy the payload and method checks for the replacement sender.
A silent refusal on reentry skips the original invocation. Changing sender cannot upgrade the selected method. Switching to another method requires a different
unrestricted payload, an unrestricted destination and the same stateless handler.

With `fluxzero.auth.broadMethodSelection=true` (`FLUXZERO_AUTH_BROAD_METHOD_SELECTION`, default from
`fluxzero.defaults.version=2026.12.20`), compare the specific input and priority across visibility,
inheritance, passive attributes and context parameters. Preserve active answers and refusals when
a passive fallback exists. Report a failed role lookup to the active caller, even for passive candidates. Include stateful roots and members after association
lookup and compare HTTP methods per route, including in classes with WebSocket routes. An explicit false
retains the narrow rule. Expiration applies to each method separately. Socket endpoints, WebSocket handshakes
and frames keep their ordinary selection even on `ANY` routes.

```java
record GetAccess() {}

@RequiresUser
class AccessHandler {
    @HandleQuery @RequiresAnyRole("editor")
    String editor(GetAccess query) { return "editable"; }

    @HandleQuery
    String reader(GetAccess query) { return "read-only"; }
}
```

```kotlin
data object GetAccess

@RequiresUser
class AccessHandler {
    @HandleQuery @RequiresAnyRole("editor")
    fun editor(query: GetAccess): String = "editable"

    @HandleQuery
    fun reader(query: GetAccess): String = "read-only"
}
```

Register one endpoint design for the query. Add a positive base-role gate if
roleless access is not permitted. Do not use independent consumers as an exclusive fallback chain: each group can
process the request separately. Use a distinct, explicitly public route if anonymous behavior is part of the product.

These annotations also work on payloads, classes, constructors and packages. A payload-level denial gates the
message before business handling; it is not a way to select between two handler methods. Method/type/package
precedence and `@NoUserRequired` overrides still apply. Do not combine `@NoUserRequired` with a role restriction
expecting both to be enforced: the no-user-required override disables the broader authorization requirement.

## Reusable enum-valued role annotations

The SDK supports `@ForbidsAnyRole` as a meta-annotation, including enum values exposed by the application's `value`
attribute. Their `toString()` values must match what `User.hasRole(String)` recognizes. A role enum exposed by a
public Java annotation must also be publicly accessible:

```java
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.PACKAGE})
@Retention(RetentionPolicy.RUNTIME)
@ForbidsAnyRole
public @interface ForbidsRole {
    Role[] value();
    boolean throwIfUnauthorized() default true;
}
```

```kotlin
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ForbidsAnyRole
annotation class ForbidsRole(
    vararg val value: Role,
    val throwIfUnauthorized: Boolean = true
)
```

For the default throwing check, assert forbidden-role denial, allowed role, roleless caller and genuinely absent
user separately. For role-specific methods, assert the exact result for each authenticated role and verify no
forbidden state changes/effects. The fixture's default system-user fallback can disguise absence: use the explicit
anonymous fixture setup from the authorization behavior matrix for that scenario. Changing a role in application
state must affect later requests through the configured provider rather than a stale constructed test user.
