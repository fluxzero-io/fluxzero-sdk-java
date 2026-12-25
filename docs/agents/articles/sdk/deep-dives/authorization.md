# Authorization in depth

`io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole`,
`io.fluxzero.sdk.tracking.handling.authentication.ForbidsAnyRole`,
`io.fluxzero.sdk.tracking.handling.authentication.ForbidsUser`

## Purpose

This article has the less common forms of authorization. Start with `/docs/sdk/manuals/authorization`.

| Need | Use |
| --- | --- |
| Another answer for one role, for the same message | Two methods in one handler class |
| A role annotation with the roles of the application | An own annotation with `@RequiresAnyRole` on it |
| A command only for someone who is not signed in | `@ForbidsUser` |
| A command from a handler with the rights of the sender | `new Message(command).addUser(sender)` |

## Another answer for one role

```java
public record GetPrice(@NotNull ProductId productId) implements Request<Price> {
}

public class Prices {
    @HandleQuery
    Price handle(GetPrice query) {
        return listPrice(query.productId());
    }

    @HandleQuery
    @RequiresRole(Role.MANAGER)
    Price handleForManager(GetPrice query) {
        return costPrice(query.productId());
    }
}
```

A manager gets the answer of the second method, everyone else that of the first. The method with a role that fits the
sender goes first, whatever the order in the class. Keep the two methods in one class, with the same parameters.

In two classes this works only when both have a role annotation with `throwIfUnauthorized = false`: one with
`@RequiresAnyRole`, the other with `@ForbidsAnyRole`. Otherwise the class that does not fit refuses the sender.

## An annotation with your own roles

`@RequiresRole` in the starter application is an annotation of the application. `@RequiresAnyRole` on it makes it
work; the names in the enum are compared with `User.hasRole`:

```java
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.PACKAGE})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@RequiresAnyRole
public @interface RequiresRole {
    Role[] value();
}
```

In the same way, `@ForbidsAnyRole` makes an annotation such as `@ForbidsRole`, `@RequiresUser` one such as
`@SignedIn`, and `@NoUserRequired` one such as `@PublicAccess`. On a method, such an annotation replaces the one on
the class.

## Only without a user

```java
@ForbidsUser
public record RequestAccount(@NotNull AccountRequestId requestId, @NotBlank String email) {
    @Apply
    AccountRequest apply() {
        return new AccountRequest(requestId, email);
    }
}
```

A signed-in sender is refused with an `UnauthorizedException`, and so is the system user. A handler can therefore not
send this command by itself, and a test sends it with `whenCommandByUser((User) null, command)`.

## What a handler may send

A command that a command or event handler sends has the system user as its sender, not the user of the message that it
handles. The requirement of the first command is then the only one that guards the sender:

```java
public class Cancellations {
    @HandleCommand
    void handle(RequestCancellation command, Sender sender) {
        Fluxzero.sendCommandAndWait(new CancelAnyOrder(command.orderId()));
    }
}
```

A customer who may send `RequestCancellation` cancels the order here, although `CancelAnyOrder` requires a manager. To
apply the rights of the sender, send it as that user: `new Message(command).addUser(sender)`. It is then refused.

## Edge cases

- **Skip instead of refuse.** `throwIfUnauthorized = false` skips the handler without an error. When no other handler
  answers, the sender waits until the request times out. On a payload it is skipped for every handler.
- **The role of a user in a test.** The provider looks the user up, also when a test passes a `Sender` object. Create
  the profile with a command in `given` before a test that depends on its role.
- **A role that changes.** With `ResolvesUsersById` the next message has the new role; see `/docs/sdk/manuals/users`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `throwIfUnauthorized = false` for an ordinary refusal | The default, which tells the sender |
| Spread the answers per role over several classes | One class with a method for each |
| Make the system user a user without rights | A role that fits everything the application sends itself |

## More

The Javadoc of the annotations has the exact contract. Users and the user provider are in `/docs/sdk/manuals/users`,
the sender of a message in `/docs/sdk/manuals/sending`.
