# Users and the sender of a message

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

## The user type and its provider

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
        UserProfile profile = Fluxzero.loadModel(new UserId(id.toString()), UserProfile.class).get();
        return profile == null ? null : new Sender(profile.userId(), profile.role());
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

| Need | Use |
| --- | --- |
| The ID of the sender in a handler, `@Apply` or `@AssertLegal` | A `UserId` parameter |
| The role of the sender, or other data of the user | A `Sender` parameter; not in `@Apply` |
| A new piece of data that rules need about the sender | A field in `Sender`, filled in `getUserById` |
| The user that the application acts as when it sends a message itself | `getSystemUser()` |
| Send as a user in a test | `whenCommandByUser(userId, command)`, after a `given` that creates the user |
| Send as a user from a handler | `new Message(command).addUser(sender)`; see `/docs/sdk/manuals/sending` |

## Edge cases

- **An ID that the provider does not know.** When `getUserById` returns `null` for the sender of a message, the
  message is handled as sent without a user: `Sender` is `null`, `@RequiresUser` refuses it with an
  `UnauthenticatedException`, and the provider logs a warning. A `UserId` parameter still gets the stored ID.
  Every user that can sign in must therefore be found by `getUserById`.
- **Without `ResolvesUsersById`.** The message stores the whole user. A handler then sees the role as it was
  when the message was sent, and `getUserById` is not asked.
- **In a test.** `ByUser` with an ID asks `getUserById` first; for an unknown ID the test fails with `User ...
  could not be provided`. `ByUser` with a `Sender` object does not skip the lookup when the provider resolves by
  ID: the role of the stored user counts, not the role of the object.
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
| Catch every exception in `getUserById` and return `null` | Return `null` only when the user does not exist |

## Types

```java
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import io.fluxzero.sdk.tracking.handling.authentication.User;
```

## More

How the provider is registered, and how a web request gets its user from a session or a token, is in
`/docs/sdk/authentication/authorization` and `/docs/sdk/authentication/http-identity`. Roles and requirements are
in `/docs/sdk/manuals/authorization`.
