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

If the same query must return different results by role, one authenticated handler with an explicit branch is a
clear alternative to competing silent-filter handlers:

```java
@Component
final class RenderingEndpoint {
    @HandleQuery
    @RequiresUser
    String choose(RenderingChoice query, User user) {
        return user.hasRole("editor") ? "editable" : "read-only";
    }
}
```

```kotlin
@Component
class RenderingEndpoint {
    @HandleQuery
    @RequiresUser
    fun choose(query: RenderingChoice, user: User): String =
        if (user.hasRole("editor")) "editable" else "read-only"
}
```

One handler class may instead declare several methods that match a message equally well and that differ in who may
call them: methods declared in the same class with the same visibility (both `public` or both not), the same
parameter types and an equal handler annotation (same attributes), or methods for the same web routes (the same
request method, origin and path pattern, spelled the same way). The caller gets a method whose own annotation the caller satisfies, otherwise a method without an
authorization annotation of its own, regardless of declaration order. A caller that satisfies several annotated
methods gets the first of those by method name, and so does a caller for which several methods without an annotation
remain. A static and an instance method, or a `@LocalHandler` method and a tracked method, are not alternatives for
each other: there the existing order applies (a local method handles the message where it is sent). The sender of a
handled message is resolved once more than before for such a group, so keep `UserProvider.fromMessage` cheap. A method without its own annotation
keeps the class- or package-level requirement, such as `@RequiresUser`; that requirement does not tell the methods
apart. A method that matches
less well, such as `handle(Object)` or one with other parameters, never takes over a message that the best matching
method refuses. When the caller may call none of the equally matching methods, the denial of the selected method
stands (its exception, or its silent skip). A role lookup that fails is reported and is not answered by another
method. Inspection order still decides, as before, between methods that are declared in another way or in different types, in a
`@Stateful` handler and its `@Member` handlers, and in a `@SocketEndpoint` or a class with WebSocket routes; branch
on the role in one method there. A payload that handles itself follows the rule like any handler class, except a `@TrackSelf` payload with web routes.

```java
@HandleQuery
@RequiresAnyRole("editor")
String editor(RenderingChoice query) { return "editable"; }

@HandleQuery
String reader(RenderingChoice query) { return "read-only"; }
```

```kotlin
@HandleQuery
@RequiresAnyRole("editor")
fun editor(query: RenderingChoice): String = "editable"

@HandleQuery
fun reader(query: RenderingChoice): String = "read-only"
```

These are alternative endpoint designs, not two components to register together. Add a positive base-role gate if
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
user separately. For the single-handler role branch, assert the exact result for each authenticated role and verify no
forbidden state changes/effects. The fixture's default system-user fallback can disguise absence: use the explicit
anonymous fixture setup from the authorization behavior matrix for that scenario. Changing a role in application
state must affect later requests through the configured provider rather than a stale constructed test user.
