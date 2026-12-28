# Users and senders

`io.fluxzero.sdk.tracking.handling.authentication.User`,
`io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider`,
`io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById`

## Purpose

Every message carries who sent it. Fluxzero does not know what a user of the application is; the application says
so with three classes. The starter application has all three. Change them to fit the domain; do not add a second
user type.

| Class | What it is |
| --- | --- |
| `UserId` | The typed ID of a user, marked with `@SenderId`; see `/docs/sdk/manuals/ids` |
| `Sender` | The user as handlers see it: the ID and what authorization needs, such as the role |
| `SenderProvider` | Makes a `Sender` from an ID, and names the system user |

## User type and `UserProvider`

```java
public record Sender(UserId userId, Role role) implements User {
    public static final Sender system = new Sender(new UserId("system"), Role.ADMIN);

    @Override
    public String id() {
        return userId.toString();
    }

    @Override
    public boolean hasRole(String role) {
        return this.role != null && this.role.name().equals(role);
    }
}
```

```java
public class SenderProvider extends AbstractUserProvider implements ResolvesUsersById {
    public SenderProvider() {
        super(Sender.class);
    }

    @Override
    public User getUserById(Object id) {
        UserId userId = new UserId(id.toString());
        UserProfile profile = Fluxzero.loadModel(userId, UserProfile.class).get();
        return new Sender(userId, profile == null ? null : profile.role());
    }

    @Override
    public User getSystemUser() {
        return Sender.system;
    }
}
```

The user is a Model of the application, here `UserProfile`, created and changed with commands like any other.
With `ResolvesUsersById` a message stores only the ID of its sender, and the provider loads the user each time a
message is handled. A change of the role therefore counts from the next message on.

An ID without a profile gives a user without a role: signed in, but refused wherever a role is required. A test
can then send as any user ID without creating the user first.

| Need | Use |
| --- | --- |
| The ID of the sender in a handler, `@Apply` or `@AssertLegal` | A `UserId` parameter |
| The role of the sender, or other data of the user | A `Sender` parameter; not in `@Apply` |
| A new piece of data that rules need about the sender | A field in `Sender`, filled in `getUserById` |
| The user that the application acts as when it sends a message itself | `getSystemUser()` |
| Send as a user in a test | `whenCommandByUser(userId, command)`; create the user in a `given` only when the role matters |
| Send as a user from a handler | `new Message(command).addUser(sender)`; see `/docs/sdk/manuals/sending` |

## Edge cases

- **An ID without a profile.** The user has no role: `@RequiresUser` lets it pass, and a required role refuses
  it with an `UnauthorizedException`.
- **A provider that returns `null` for a stored sender ID.** Handling fails with an `UnauthenticatedException`,
  even on a public handler; the unresolved sender is not anonymous. The provider logs a warning. Initial fixture
  lookup can fail earlier with `User ... could not be provided`. Return a user without a role for an identified
  user without a profile.
- **Without `ResolvesUsersById`.** The message stores the whole user. A handler then sees the role as it was
  when the message was sent, and `getUserById` is not asked.
- **A `Sender` object in a test.** With `ResolvesUsersById` the provider still looks the user up: the role of the
  stored user counts, not the role of the object.
- **A message without a sender.** A `Sender` or `UserId` parameter is then `null`; declare it `@Nullable` where
  that can happen. A message that the application sends itself has the system user, not `null`.
- **What a handler sends.** A command or query sent from a command or event handler has the system user as its
  sender; from a web endpoint it has the user of the request. See `/docs/sdk/manuals/sending`.

## Do not

| Do not | Use instead |
| --- | --- |
| Put the user ID in a payload | A `UserId` parameter |
| Call `User.getCurrent()` in `@Apply` or a rule | A `UserId` or `Sender` parameter |
| Keep the role only in the identity provider or the session | In the user's Model, read by `getUserById` |
| Return `null` from `getUserById` for an unknown ID | A user without a role |

## Types

```java
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import io.fluxzero.sdk.tracking.handling.authentication.User;
```

## More

Signing in with a browser is in `/docs/sdk/manuals/sign-in`, and setting it up in `/docs/sdk/guides/sign-in-users`.
How the provider is registered, and how a web request with a token gets its user, is in
`/docs/sdk/authentication/authorization` and `/docs/sdk/authentication/http-identity`. Roles and requirements are in
`/docs/sdk/manuals/authorization`.
