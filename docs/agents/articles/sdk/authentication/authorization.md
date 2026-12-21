# Connect identity to application permissions

Use the application's `UserId`, `Sender` and `SenderProvider` from `/docs/sdk/manuals/users`. Keep one set of these
classes. The provider implements `ResolvesUsersById` and resolves the role from the user's Model for each message.
An identified user without a profile gets a `Sender` with no role. Authentication establishes that identity;
`getUserById` only looks it up. For browser credentials, follow `/docs/sdk/authentication/http-identity`.

## Define application roles

Keep roles in the application, not in the identity provider. A role can include other roles:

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

The application's `Sender.hasRole(String)` maps the name to this enum and calls `requestedRole.matches(role)`.
Unknown role names and a sender with no role return false. Keep `User.id()` explicit and stable; its default
`Principal.getName()` delegates to it. A display name is not an identity.

Use the starter's enum-valued annotation for command and query permissions:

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

Put `@RequiresUser` on the root package. Use `@RequiresRole` on a payload or feature package for its coarse-grained
permission. Ownership belongs in an `@AssertLegal` method with the Model and sender; see
`/docs/sdk/manuals/authorization`. When a transition stores its actor, inject `UserId` into `@Apply`, not `Sender`.
Reconstruction then needs only the stored identity, not a current role lookup.

## Register the same provider in production and fixtures

The starter uses `META-INF/services/io.fluxzero.sdk.tracking.handling.authentication.UserProvider`, containing the
fully qualified provider class name. Keep that descriptor aligned with the class when changing packages. It also
serves plain `TestFixture.create(...)`; a fixture does not start Spring. Spring registers a provider bean with its
builder, and an explicitly constructed fixture can use `DefaultFluxzero.builder().registerUserProvider(...)`.
The IDP dependency alone does not provide the application's mapping.

Do not catch every lookup failure and return null: a missing profile, a storage outage and a programming defect
are different outcomes. Return a roleless sender for an identified user without a profile; preserve real lookup
failures. Login or provisioning remains an explicit application flow. An authenticated subject does not acquire
an administrative role merely because it has no profile yet.

## Policy precedence

On a payload, type policy precedes the nearest package policy. On a handler, method policy precedes class and
then the nearest package. A nearer package with authorization annotations replaces broader package policies;
unrelated annotations do not stop inheritance. Requirements declared together still apply together. Payload and
handler policies must both permit a request: opening a handler does not open its protected command.

Use `@NoUserRequired` for deliberate public endpoints such as login, callback and health routes. It overrides the
broader user requirement at that policy level. It does not open commands those endpoints send. Keep default
throwing behavior for denial. `throwIfUnauthorized = false` skips a handler and produces no response if nothing
else answers. For role-dependent alternatives, use the method pattern in `/docs/sdk/manuals/authorization`;
`/docs/sdk/authentication/role-fallbacks` owns the detailed matching contract.

Inherited type/interface annotations still participate. Ancestor package policy uses the payload or handler's
defining class loader. If several JARs define the same `package-info`, the class loader selects one; policies from
those JARs are not combined. Check packaged behavior when a module boundary affects policy.

## Stored identity and older applications

With current defaults, `AbstractUserProvider` stores IDs only for a provider implementing `ResolvesUsersById`.
Older complete-user messages remain readable. Preserve mappings for historical IDs while retained messages need
them. `fluxzero.auth.useUserIdMetadata` explicitly overrides the write choice; enabling it without the marker
logs a warning. ID reading dates from defaults `2026.08.04`; the marker requirement dates from `2026.12.11`.

A stored ID that the provider cannot resolve fails authentication, even on a public handler. It is not an
anonymous request and must not inherit another active user. Explicit `Message.addUser(null)` represents anonymous
handling. Never use `$system` or the string `null` as an ordinary user ID.

`@SenderId` reads identity from stored metadata without resolving roles. A tagged type used as an unrelated
annotated parameter, such as `@PathParam`, keeps that binding; use an explicit `@SenderId` parameter annotation
when necessary. During Model replay, legacy `Sender` parameters use the stored sender or null, never the active
user that requested the load. `fluxzero.model.replayActiveUserFallback` defaults to false. The legacy Aggregate
counterpart defaults to true. These compatibility overrides are for existing transitions, not a reason to use
`Sender` in a new `@Apply` method.

## Test permissions independently

Seed profiles using JSON commands. Pass a user ID to `whenCommandByUser` or `whenGetByUser` so provider lookup is
exercised. Test an exact role, an inherited role, a denied role, a roleless identified user and an anonymous caller
separately. For ownership, create as one user, observe the state through a later query, and attempt the action as
both that owner and another user.

A constructed `Sender` skips only the fixture's initial lookup; ID metadata and refreshing providers can still
resolve it later. `...ByUser` establishes trusted identity directly and does not prove cookie authentication.
Use `/docs/sdk/testing/http-authentication` for that boundary. `withProductionUserProvider()` switches to the
process-wide provider and removes the fixture's system fallback; it does not retain a provider configured only
on the fixture builder.

SDK authentication errors omit user IDs and handler names. Application-authored functional messages remain
caller-facing, so keep them suitable for that caller.
