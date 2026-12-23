# Who may do what

`io.fluxzero.sdk.tracking.handling.authentication.RequiresUser`,
`io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole`

## Purpose

Authorization decides whether the sender may send a command or query at all. It is declared on the payload with an
annotation and checked before anything else happens.

There are two kinds of "may":

| The question | Where it goes |
| --- | --- |
| May a sender with this role do this at all? | An annotation on the payload |
| May this sender do it with this Model, such as their own order? | An `@AssertLegal` rule that takes the Model and the sender |

## A role

```java
@RequiresRole(Role.MANAGER)
public record CancelAnyOrder(@NotNull OrderId orderId) {
    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.CANCELLED);
    }
}
```

A sender without the role is refused with an `UnauthorizedException`, and a message without a sender with an
`UnauthenticatedException`. `@RequiresRole` and the `Role` enum belong to the application: the starter application
has them, built on `@RequiresAnyRole` of the SDK. The same annotation goes on a query.

| Need | Use |
| --- | --- |
| A signed-in user, whatever the role | `@RequiresUser` |
| One of several roles | `@RequiresRole({Role.MANAGER, Role.SUPPORT})` |
| A role that includes another | In the `Role` enum: `MANAGER(SUPPORT)`, `ADMIN(MANAGER)`. An admin then passes `@RequiresRole(Role.SUPPORT)` |
| The same for every payload of a feature | The annotation on the package, in `package-info.java` |
| An exception inside such a package | The annotation on the payload; the most specific one counts |
| No user needed | `@NoUserRequired` |
| A different handler for one role than for everyone else, for the same message | Two methods in one handler class: one with `@RequiresAnyRole("admin")`, the other with `@ForbidsAnyRole("admin")` or without a role annotation |

Put `@RequiresUser` on the root package of the application, so that nothing is open by accident.

## The sender's own data

```java
@RequiresUser
public record CancelOrder(@NotNull OrderId orderId) {
    @AssertLegal
    void assertOwnOrder(Order order, Sender sender) {
        if (sender.role() != Role.MANAGER && !order.customerId().equals(sender.userId())) {
            throw OrderErrors.notYourOrder;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.CANCELLED);
    }
}
```

Whether an order is the sender's own depends on the order, so it is a rule. A query limits its result in the same
way, with the sender as parameter:

```java
public record GetMyOrders() implements Request<List<Order>> {
    @HandleQuery
    List<Order> handle(UserId senderId) {
        return Fluxzero.search(Order.class).match(senderId, "customerId").fetch(100, Order.class);
    }
}
```

## Edge cases

- **Nothing declared.** A payload without any of these annotations, in a package without one, is open to everyone,
  also to a message without a sender.
- **The most specific annotation counts.** On a payload: the class, then its package, then the packages above
  it. On a handler: the method, then the class, then the packages. `@NoUserRequired` on a payload in a package with
  `@RequiresUser` makes that payload open.
- **A payload and its handler.** Both are checked, so the strictest counts. To open a command or query in a package
  that requires a user, put `@NoUserRequired` on the payload; the same annotation on its handler method does not
  open it.
- **Web endpoints.** A request has no payload class of its own, so there the annotation goes on the endpoint
  method or class: `@NoUserRequired` on a health check in a package with `@RequiresUser`. The commands and queries
  that an endpoint sends keep their own requirements.
- **Two handlers for one message, by role.** Put them in one class, as two methods with the same parameters:
  one with `@RequiresAnyRole("admin")`, the other with `@ForbidsAnyRole("admin")` or without a role annotation.
  The method that fits the sender answers, whatever the order of the methods. In two classes it only works when
  both annotations have `throwIfUnauthorized = false`; otherwise the sender gets an `UnauthorizedException` from
  whichever class comes first. With `throwIfUnauthorized = false` on both, a message without a sender is skipped
  by both and gets no answer.
- **A role annotation without a role.** `@RequiresAnyRole` with an empty list, or an annotation of your own used
  without a role, lets every signed-in sender in and skips a message without a sender without an error. A web
  request then gets no answer and times out. Always name a role, or use `@RequiresUser`.
- **Order of the checks.** Authorization runs before validation and before the rules.
- **Messages that the application sends itself.** A command that a handler sends without a user has the system
  user as its sender. What the system user may do is decided by the user provider of the application.
- **In a test.** A message without `ByUser` is sent as the system user. A sender without the role is tested with
  `whenCommandByUser(customer, command)`; a message without a sender is described in
  `/docs/sdk/manuals/test-fixture`.
- **The role of a user in a test.** The standard provider implements `ResolvesUsersById`, so the stored profile
  determines the role, including when a test passes a constructed `Sender`. Create the profile with a JSON
  command in `given` before a test that depends on its role. Whole-user metadata belongs to providers that do
  not implement this standard or explicitly retain compatibility behavior.

## Do not

| Do not | Use instead |
| --- | --- |
| Check a role with `if` in a handler or `@Apply` | An annotation on the payload |
| Put the requirement of a command or query on its handler | On the payload or its package: one place |
| Check ownership with an annotation or in the web endpoint | An `@AssertLegal` rule with the Model and the sender |
| Put the user ID in the payload and compare it | A `Sender` or `UserId` parameter |
| Return everything from a query and let the screen filter | Limit the search by the sender |
| Leave a new feature without a requirement | `@RequiresUser` on the root package |

## Types

```java
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.NoUserRequired;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
```

## More

The user type and the user provider are in `/docs/sdk/manuals/users`; setting up roles and sign-in is in
`/docs/sdk/authentication/authorization`. The Javadoc of
`RequiresAnyRole`, `ForbidsAnyRole` and `ForbidsUser` lists the other annotations.
