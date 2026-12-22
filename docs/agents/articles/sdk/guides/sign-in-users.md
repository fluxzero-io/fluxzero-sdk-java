# Sign in users

This guide shows how a person signs in to the application in a browser, and how that person becomes the `Sender`
of the messages. Use it when the application has accounts. A project from `fz init` already contains everything
below; in that case read it to know what to adapt.

The library `io.fluxzero.idp:client-bff` does the sign-in: it serves the login, session and logout endpoints,
keeps the tokens on the server and gives the browser only a session cookie. The application writes one class that
says which user of the application a signed-in person is.

## 1. Add the library

```xml
<dependency>
  <groupId>io.fluxzero.idp</groupId>
  <artifactId>client-bff</artifactId>
  <version>${fluxzero-idp.version}</version>
</dependency>
<dependency>
  <groupId>io.fluxzero.idp</groupId>
  <artifactId>test-support</artifactId>
  <version>${fluxzero-idp.version}</version>
  <scope>test</scope>
</dependency>
```

In a Spring Boot application the library starts by itself. It serves these endpoints, where `{applicationId}` is
the ID of the application:

| Endpoint | What it does |
| --- | --- |
| `GET /auth/{applicationId}/login` | Starts the sign-in and receives the answer of the identity provider |
| `GET /auth/{applicationId}/session` | Says who is signed in; 401 when nobody is |
| `POST /auth/{applicationId}/logout` | Ends the session |
| `GET /auth/{applicationId}/client.js` | A small script for the frontend |

## 2. Map the person to a user of the application

```java
public class AppOidcUserMapper implements FluxzeroOidcUserMapper {
    @Override
    public Sender map(FluxzeroOidcUser user, WebRequest request) {
        UserId userId = new UserId(Fluxzero.idForName(user.issuer() + "\n" + user.subject()));
        return (Sender) Fluxzero.get().userProvider().getUserById(userId);
    }
}
```

Name the class in the file `src/main/resources/META-INF/services/io.fluxzero.idp.bff.OidcUserMapper`:

```text
com.example.shop.authentication.AppOidcUserMapper
```

- The identity provider says who the person is: `issuer()` and `subject()` together. Use both as the key.
- The application says what the person may do. `getUserById` reads the role from the user's Model; see
  `/docs/sdk/manuals/users`. A claim of the identity provider gives no role.
- Return `null` to refuse the person.
- The mapper runs for every web request, so a changed role counts from the next request on.

## 3. Create the user of the application

Signing in does not create a user. Choose when a user comes into being: an administrator creates or invites the
user, or a person registers. The starter creates a user without a role at the first sign-in; keep that only when
anyone who can sign in may have an account.

## 4. Protect the endpoints

`@RequiresUser` on the root package asks for a signed-in user everywhere. Open single endpoints with
`@NoUserRequired`. Roles are in `/docs/sdk/manuals/authorization`.

## 5. Use it in the frontend

```javascript
const {createOidcClient} = await import(authBaseUrl + 'client.js');
const auth = createOidcClient(authBaseUrl);
const session = await auth.session();
if (!session) auth.login();
const response = await auth.fetch('/api/orders', {method: 'POST', body: JSON.stringify(order),
    headers: {'Content-Type': 'application/json'}});
```

`authBaseUrl` is `/auth/{applicationId}/`. The script sends the session cookie and, for a request that changes
something, the header `X-CSRF-Token`. Without that header a `POST`, `PUT`, `PATCH` or `DELETE` with a cookie is
refused with 403.

## Test it

The local environment runs an identity provider of its own, so sign-in works with `fz dev` without settings. In
a test, `FluxzeroIdpStub` from `test-support` is that identity provider. The starter has a test,
`SenderProviderTest`, that walks through the sign-in: the session endpoint answers 401, the login redirects to the
identity provider, and after the sign-in `/api/me` answers with the profile of the user.

Test the rules of the application without signing in, with the user as part of the test:

```java
fixture.whenGetByUser("alice", "/api/orders/o1").expectResult("/orders/order-o1.json");
```

## Keep in mind

- **A test with `...ByUser` does not test the sign-in.** It names the user directly. Keep one test that goes
  through the session cookie, as `SenderProviderTest` does.
- **Static files.** Add `/auth/*` to `ignorePaths` of `@ServeStatic`, next to `/api/*`.
- **A frontend on another host.** Set `fluxzero.auth.frontend-origin` to its origin; it must be on the same site.
- **In the cloud** the issuer, the application ID and the keys are supplied. Set them yourself only for another
  identity provider, with the `fluxzero.auth.oidc.*` properties.
- **Switch it off** with `fluxzero.auth.oidc.disabled=true`.

## See also

- `/docs/sdk/manuals/users`: the `Sender` and the user provider
- `/docs/sdk/manuals/authorization`: roles and requirements
- `/docs/sdk/guides/receive-webhooks`: a caller that is not a signed-in user
