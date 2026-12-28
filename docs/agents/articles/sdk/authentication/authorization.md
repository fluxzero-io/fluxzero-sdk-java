Use this to connect validated identity to application permissions. Authentication says who the caller is; authorization decides what that caller may do in this domain.

Create an application-owned `Sender`:

```java
public record Sender(UserId userId, Role userRole) implements User {
    public static final Sender system =
            new Sender(new UserId("system"), Role.OWNER);

    @Override
    public String id() {
        return userId.toString();
    }

    @Override
    public boolean hasRole(String role) {
        if (role == null) {
            return false;
        }
        try {
            return hasRole(Role.valueOf(role));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public boolean hasRole(Role role) {
        return role.matches(userRole);
    }

    public boolean isAuthorizedFor(UserId userId) {
        return hasRole(Role.OWNER) || this.userId.equals(userId);
    }
}
```

Use `User.id()` wherever application behavior needs the stable actor identity. The SDK requires an explicit `id()`
implementation; there is no identity fallback to a name. `User` remains a `Principal`, but `getName()` is optional and
defaults to `id()`. A separate principal/display name must stay outside identity comparisons. Recompile older
getName-only implementations after adding `id()`.

When ID metadata is enabled (`fluxzero.defaults.version >= 2026.08.04` or `fluxzero.auth.useUserIdMetadata=true`),
`AbstractUserProvider` writes this ID and passes it to `getUserById(...)` on receipt. Compatibility defaults retain
complete-user JSON, without adding an automatic `id` property; new readers still accept that older format. If IDs
change, explicitly resolve earlier stored identity values in the provider while old messages remain in flight.

From `fluxzero.defaults.version >= 2026.12.11` the ID is written only when the provider implements the marker
interface `ResolvesUsersById`; a provider without it writes the complete user. Implement it only when `getUserById(...)`
returns the complete user, with roles, for every ID the application writes. Reading stored IDs stays enabled from
`2026.08.04` regardless, so earlier messages remain resolvable. `fluxzero.auth.useUserIdMetadata=true|false` overrides
the write choice; `true` without the interface logs a warning. The provider logs the first failed lookup.

An unresolved sender ID causes `UnauthenticatedException` even for public handlers. A lookup exception
stops handling. Only an absent sender entry permits fallback to the active user. With `AbstractUserProvider`,
use `Message.addUser(null)` for explicit anonymous handling. Never assign `$system` or the string `null`
as a regular user ID.

Create roles in the app, not in the IDP client:

```java
public enum Role {
    VIEWER,
    EDITOR(VIEWER),
    OWNER(EDITOR);

    private final Role[] assumedRoles;

    Role(Role... assumedRoles) {
        this.assumedRoles = assumedRoles;
    }

    public boolean matches(Role userRole) {
        if (userRole == null) {
            return false;
        }
        if (this == userRole) {
            return true;
        }
        for (Role assumedRole : userRole.assumedRoles) {
            if (matches(assumedRole)) {
                return true;
            }
        }
        return false;
    }
}
```

Use the authorization and validation behavior-matrix article to turn the hierarchy into exact-role, inherited-role, adjacent-denial, roleless, and unauthenticated scenarios. `@RequiresUser` proves identity only; add a base-role requirement when every authenticated user is not automatically a member of that domain role.

Create a role annotation when the app needs coarse-grained role checks:

```java
@Target({TYPE, METHOD, PACKAGE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@RequiresAnyRole
public @interface RequiresRole {
    Role[] value();
}
```

Fluxzero security annotations can be applied at package, type, constructor, and method level. Package-level `@RequiresUser` is the recommended default; `@NoUserRequired` permits anonymous access and overrides broader user requirements for explicit public surfaces. An application annotation that directly carries `@RequiresUser`, `@ForbidsUser` or `@NoUserRequired` works like that annotation. When it carries several access rules, role annotations take precedence, then `@RequiresUser`, `@ForbidsUser` and `@NoUserRequired`.

For payloads, authorization annotations on the type take precedence over package policy. For handlers, precedence is method, then class, then package. In both cases, use the nearest package with authorization annotations; its policy replaces broader package policies, while requirements declared together in that package still apply together. Packages with only unrelated annotations do not stop inheritance. Put broad defaults high in the package tree and explicit exceptions only at the endpoint or payload that needs them. If multiple JARs define `package-info` for the same package, use the first definition selected by the classloader for all classes in that package; definitions from other JARs are not combined. Application packaging and classloader configuration determine this order. Ancestor authorization packages are resolved with the payload or handler class's defining loader, including when the SDK lives in a parent loader; the thread context loader does not select another application's policy.

For separate command/query handlers, payload and handler checks must both allow access: making a handler public does not remove a requirement declared on its command or query. An `editor` requirement on the payload and a `reviewer` requirement on its handler require both roles.

A typical explicit exception is a `@NoUserRequired` healthcheck method in a web package protected by `@RequiresUser`. Other endpoints still inherit the package default. The exception does not make protected commands or queries sent by the healthcheck public. Type policy includes inherited type and interface annotations; precedence between policy levels does not imply replacing individual inherited annotations.

`throwIfUnauthorized` belongs on auth annotations such as `@RequiresUser` and `@RequiresAnyRole`, not on
`@HandleQuery`. Keep the default throwing behavior for ordinary denial. With `false`, an unauthorized handler is
skipped; denial on a command/query payload skips all handlers for that payload. A silent rule on a web payload
skips the handler too, but a streamed body is only checked at invocation, where a denial fails with an exception. Skipping produces no response,
including no successful `null` response, so a caller may time out if no handler responds. Authorization is evaluated
for each request's user even when handler plans are reused. A refusal after deferred/asynchronous interception also produces no response; a handler that actually returns `null` still has a normal result. For queries whose result varies by role, one authenticated
handler with an explicit role branch is often clearer.

`@ForbidsAnyRole` is the negative role check. By default it rejects both an absent user and a user with any listed
forbidden role when the role list is nonempty; it does not grant anonymous access. An empty list allows authenticated users and silently skips absent users regardless of `throwIfUnauthorized`. Read negative roles and role-specific query results for
Java/Kotlin handler alternatives, enum-valued meta-annotations, and the roleless/anonymous test boundaries.

Register a `SenderProvider`. The code fragment below maps an already validated identity to application roles; it is deliberately not a complete production HTTP provider. `getUserById(...)` alone is not HTTP authentication. For a real frontend, follow the authenticated-frontend recipe and implement the cookie/bearer `fromMessage(...)` boundary described by production HTTP identity:

- For web requests, first respect any explicit Fluxzero user already present.
- Then read the BFF session cookie through `AppSessionStore.sender(metadata)`.
- Optionally accept `Authorization: Bearer ...` for API-style calls.
- Validate bearer tokens with `TokenValidators` and the same `OidcTenantConfig`.
- Refresh the user by loading the app's user Model/read model so role changes take effect. The application owns this mapping; the IDP client does not own domain roles.
- Return a system user for trusted internal commands.

If the application creates domain users, the provider is incomplete until `getUserById(...)` resolves those users from application state. A provider that recognizes only the system user and returns `null` for every created user makes successful user-creation commands useless to real signed-in requests.

```java
@Component
final class SenderProvider extends AbstractUserProvider
        implements RefreshingUserProvider<Sender>, ResolvesUsersById {

    SenderProvider() {
        super(Sender.class);
    }

    @Override
    public User getUserById(Object rawUserId) {
        UserId userId = rawUserId instanceof UserId typed
                ? typed : new UserId(rawUserId.toString());
        UserProfile profile = Fluxzero.loadModel(userId, UserProfile.class).get();
        return profile == null ? null : new Sender(profile.userId(), profile.role());
    }

    @Override
    public Sender refreshUser(Sender sender, HasMessage message) {
        return sender == null ? null : (Sender) getUserById(sender.userId());
    }

    @Override
    public User getSystemUser() {
        return Sender.system;
    }
}
```

A missing Model is represented by an empty `Graph`, whose `get()` returns `null`; the `profile == null` branch above is the normal absence path. Do not wrap `Fluxzero.loadModel(...).get()` in `catch (RuntimeException)` and translate every failure to `null`. That would erase the distinction between normal absence and storage, serialization, `TechnicalException`, or programming failures. Preserve the original failure in provider code and instrument that boundary. During initial request authentication, the current `AuthenticatingInterceptor` converts an exception thrown by `fromMessage(...)` to no user, so do not claim that the HTTP caller will observe the technical exception; test and monitor provider failures separately. If malformed raw identifiers are deliberately treated as unknown callers, catch only the exact identifier-conversion failure before loading application state.

The CLI starter registers its application-owned `SenderProvider` through
`META-INF/services/io.fluxzero.sdk.tracking.handling.authentication.UserProvider`, whose content is the provider's fully
qualified class name. Keep the descriptor aligned with the class/package when adapting the starter; this registration
also serves plain `TestFixture.create(...)` tests. The IDP client dependency alone does not register an application-specific
provider. Spring also registers a `UserProvider` bean with the Fluxzero builder; a plain fixture does not start Spring.
An explicit alternative is `DefaultFluxzero.builder().registerUserProvider(...)`. Use `RefreshingUserProvider` when persisted role or profile changes must affect later requests instead of trusting stale role data embedded in an earlier session.

Map validated IDP claims to existing application state according to the client credential and first-user lifecycle and an explicit provisioning policy. Successful external authentication does not itself authorize creation of a domain user. Choose pre-provisioning, administrator invitation, or explicit self-registration as the product requires, and make that choice idempotent and auditable. Do not use the system user to send an admin-only create-user command merely because an authenticated subject is missing; reserve system authority for a named, deliberate bootstrap, migration, or infrastructure operation.

Protect by default:

```java
@RequiresUser
@Path("/api")
package com.example.app;
```

Add `@NoUserRequired` only where public access is intentional:

- `/app/login`
- `/app/callback`
- public health/docs/static routes
- public webhooks that verify signatures themselves

Put fine-grained checks near the behavior:

- Use `Sender` injection in command handlers or `@AssertLegal` methods.
- When actor identity becomes persisted state, inject `Sender` directly into `@Apply`; Fluxzero resolves it from stored message metadata during replay. Do not call `User.getCurrent()` inside `@Apply` and do not accept an actor ID from an untrusted client payload.
- When only the actor's identity is needed, inject the sender's ID instead of `Sender`: annotate the application's ID class with `@SenderId` (`@SenderId public class UserId extends Id<UserProfile>`) and declare a `UserId senderId` parameter in the handler, `@Apply`, `@AssertLegal` or `@InterceptApply` method, or annotate a single parameter (`@SenderId String senderId`). The value is `User.id()` read from message metadata through `UserProvider.getUserId(...)`, converted to the parameter type, without a user lookup. It is `null` for a message without a sender. During replay it always comes from the stored event, for Models and aggregates alike, so replay does not depend on `getUserById(...)`. A parameter of the tagged type is not replaced by the sender ID when it carries another annotation such as `@PathParam`, when the payload is itself that ID type, or when it is the first parameter of a handler outside the payload class (there it stays the payload parameter); put `@SenderId` on the parameter to force sender injection.
- During replay of a `@Model`, `Sender` comes from the stored event only: its user metadata, or `null` when the event has none or `getUserById(...)` no longer resolves the stored ID. An `@Apply` whose message carries only the ID of its sender keeps its result with the event when the Runtime supports that, so it does not run again and keeps the user as it was. There is no fallback to the active user that triggers the replay, so make the parameter nullable when such events can exist. `fluxzero.model.replayActiveUserFallback` (`FLUXZERO_MODEL_REPLAY_ACTIVE_USER_FALLBACK`, default `false`) restores that fallback when `true`. Legacy `@Aggregate` events keep it unless `fluxzero.aggregate.replayActiveUserFallback` (`FLUXZERO_AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK`, default `true`) is `false`. Both are resolved once at application start. Only `@Apply` methods are affected: every message handler (`@HandleEvent`, `@HandleCommand` and other `@HandleMessage` annotations) still receives the active user, or its ID, for a message without a sender.
- Keep object ownership checks in domain rules.
- Keep elevated-role checks in command annotations or legal assertions.
- Do not trust frontend route guards as the only authorization layer.

Test ownership with `whenCommandByUser` or the matching web helper, then load/query the state in a later fixture step and attempt the protected action as both the original actor and another user. This proves dispatch metadata, replayed ownership, and authorization together; directly calling `apply(...)` does not.

Also test the configured lookup path whenever created users must be able to sign in. Register the real provider on the builder, keep the fixture's normal provider wrapper, create the profile as setup, and pass the user ID rather than a constructed `Sender` to a `...ByUser` operation:

```java
TestFixture.create(
                DefaultFluxzero.builder().registerUserProvider(new SenderProvider()),
                CreateUser.class, ProfileEndpoint.class)
        .givenCommands(new CreateUser(viewerId, "Viewer", Role.VIEWER))
        .whenGetByUser(viewerId, "/api/users/me")
        .expectWebResult(response -> response.getStatus() == 200);
```

The normal fixture wraps the builder-configured provider with `TestUserProvider`; ID lookup still delegates to that configured provider. Passing a ready-made `Sender` skips only the fixture's initial `getUserById(...)` call; it still needs a working provider
for metadata propagation. ID-based metadata can trigger lookup during message handling, and a refreshing provider can
reload the current user and roles. Seed the corresponding application user and verify the identity and permissions
observed by the handler. Use the ID-based scenario above to test initial lookup explicitly.

Both forms bypass real HTTP credential extraction: `...ByUser` puts `$user` on the message after accepting or resolving the supplied identity. Add the raw cookie/bearer scenarios from HTTP authentication boundary testing before claiming a proxy-facing sign-in path works.

`withProductionUserProvider()` has a different purpose: it disables the fixture's system-user fallback and switches to the process-wide `UserProvider.defaultUserProvider`, which is useful for unauthenticated behavior. It does not preserve an arbitrary provider registered only on the fixture builder. Use it in a separate anonymous/no-fallback scenario, not in the configured-provider lookup test above.


SDK-generated authentication and role-denial messages omit user IDs and handler names, including during automatic
WebSocket handshakes. Explicit application `FunctionalException` messages (also custom authentication and
authorization messages) remain caller-facing and unchanged. Keep those messages suitable for the intended caller.
