# Sign-in

`io.fluxzero.idp:client-bff`

## Purpose

The library `client-bff` lets people sign in to the application with a browser. The sign-in happens in the backend: the
library talks to the identity provider, keeps the tokens on the server and gives the browser only a session cookie. The
steps to set it up are in `/docs/sdk/guides/sign-in-users`.

| Where the application runs | Identity provider |
| --- | --- |
| Locally | The environment of `fz dev` runs one |
| Deployed on Fluxzero | The platform supplies it, with the application ID and the keys |
| Another provider must be used | Set the `fluxzero.auth.oidc.*` properties |

## Endpoints

| Endpoint | What it does |
| --- | --- |
| `GET /auth/{applicationId}/login` | Starts the sign-in and receives the answer of the identity provider |
| `GET /auth/{applicationId}/session` | Says who is signed in; 401 when nobody is |
| `POST /auth/{applicationId}/logout` | Ends the session |
| `GET /auth/{applicationId}/client.js` | A small script for the frontend |

## User mapper

A `FluxzeroOidcUserMapper` says which user of the application a signed-in person is.

- `issuer()` and `subject()` together are the key of the person. Use both.
- The mapper runs for every web request, so a changed role counts from the next request on.
- The role comes from the user's Model, not from a claim of the identity provider; see `/docs/sdk/manuals/users`.
- `null` refuses the person.

## Frontend

| Call of `client.js` | What it does |
| --- | --- |
| `auth.session()` | Gives the session, or nothing when nobody is signed in |
| `auth.login()` | Opens the login. The backend itself answers 401 and does not redirect |
| `auth.fetch(...)` | Adds the header `X-CSRF-Token`. Without it a `POST`, `PUT`, `PATCH` or `DELETE` with a session cookie gets a 403 |

The page holds no token and does not talk to the identity provider.

## Settings

| Need | Property |
| --- | --- |
| A frontend on another host | `fluxzero.auth.frontend-origin`, with its origin; it must be on the same site |
| Another identity provider | `fluxzero.auth.oidc.*` |
| Switch it off | `fluxzero.auth.oidc.disabled=true` |

## Testing

`FluxzeroIdpStub` from `test-support` is the identity provider in a test. `SenderProviderTest` in the starter walks
through the sign-in: the session endpoint answers 401, the login redirects to the identity provider, and after the
sign-in `/api/me` answers with the profile of the user. A test with `...ByUser` names the user directly and does not
test the sign-in.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep a token in the browser | The session cookie of the library |
| Take a role from a claim of the identity provider | The user's Model |
| Send a `POST` from the page with a plain `fetch` | `auth.fetch` |

## More

`/docs/sdk/manuals/authorization` has roles and open endpoints. A caller that is not a person is in
`/docs/sdk/guides/receive-webhooks`.
