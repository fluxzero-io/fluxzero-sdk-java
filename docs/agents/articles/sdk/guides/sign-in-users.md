# Sign in users

This guide shows how to let a person sign in with a browser, and how to make that person the sender of the messages.

A project from `fz init` already contains all of this. In that project, only change steps 2 and 3 where the application
needs something else.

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

No setting is needed, locally or on Fluxzero. If the application must use its own identity provider, see
`/docs/sdk/manuals/sign-in`.

## 2. Map the identity to an application user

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

Write the `Sender` and its user provider as in `/docs/sdk/manuals/users`. If a person must be refused, return `null`.

## 3. Create the application user

Signing in does not create a user. Choose who does:

- If only invited people may enter, let an administrator create the user.
- If anyone may have an account, create the user at the first sign-in, as the starter does.

## 4. Protect the endpoints

Put `@RequiresUser` on the root package. If an endpoint must be open, put `@NoUserRequired` on it; see
`/docs/sdk/manuals/authorization`.

## 5. Use `client.js` in the frontend

```javascript
const {createOidcClient} = await import(authBaseUrl + 'client.js');
const auth = createOidcClient(authBaseUrl);
if (!await auth.session()) auth.login();
const response = await auth.fetch('/api/orders', {method: 'POST', body: JSON.stringify(order),
    headers: {'Content-Type': 'application/json'}});
```

1. Set `authBaseUrl` to `/auth/{applicationId}/`.
2. Send a person without a session to `auth.login()`.
3. Send every request that changes something with `auth.fetch`; without it the request is refused.

If you replace the page of the starter, keep these calls. If the application serves the page itself, add `/auth/*` to
`ignorePaths`; see `/docs/sdk/manuals/serve-static`.

## 6. Test the sign-in

Start the local environment and sign in on the page. Keep one test that goes through the sign-in itself, with
`FluxzeroIdpStub` from `test-support`; `SenderProviderTest` in the starter is an example.

Test everything else with the user as part of the test:

```java
fixture.whenGetByUser("alice", "/api/orders/o1")
        .expectResult("/orders/order-o1.json");
```

## See also

- `/docs/sdk/manuals/sign-in`: the endpoints of the library, its settings and the session.
- `/docs/sdk/manuals/users`: the `Sender` and the user provider.
- `/docs/sdk/manuals/authorization`: roles.
