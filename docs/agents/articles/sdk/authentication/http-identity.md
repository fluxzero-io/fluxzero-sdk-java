# Establish a browser user's identity

For a browser application, use the BFF session flow in `/docs/sdk/authentication/idp-bff`: the server validates the
identity-provider callback and stores tokens server-side; the browser receives an opaque HTTP-only session cookie.
The proxy forwards that cookie but does not authenticate it. `@RequiresUser` enforces an established identity;
it does not turn a cookie into one.

## Resolve the session at the provider boundary

Extend the application's provider from `/docs/sdk/manuals/users` with `fromMessage`. The following method assumes
that the BFF already provides `AppSessionStore.sender(metadata)`, which validates and looks up its opaque session.
That is an application integration, not an SDK cookie parser or a substitute for the login flow.

```java
@Override
public User fromMessage(HasMessage message) {
    if (containsUser(message.getMetadata())) {
        return super.fromMessage(message);
    }
    if (!(message.toMessage() instanceof WebRequest)) {
        return null;
    }
    return AppSessionStore.sender(message.getMetadata())
            .map(sender -> getUserById(sender.userId()))
            .orElse(null);
}
```

Keep explicit Fluxzero user metadata authoritative, including an explicit anonymous marker. `super.fromMessage`
reads trusted complete-user metadata or resolves a stored ID; it does not validate HTTP credentials. Only inspect
raw cookies for a real `WebRequest`. A command with similarly named metadata must not authenticate itself as an
HTTP request. Never treat a raw cookie value, query parameter or client-supplied user ID as a validated subject.

Resolve the session's identity against current application roles. An identified subject without a profile remains
roleless as described in `/docs/sdk/authentication/authorization`; creating its profile requires the application's
explicit provisioning policy. For already established sessions, use `RefreshingUserProvider` when their embedded
user state needs refreshing. The provider's `getSystemUser()` is for trusted internal work, not an anonymous visitor.

## Test the real credential boundary

Make login and callback endpoints explicitly public. Protect the API package and its payloads. Test a raw
`whenWebRequest` carrying a valid session cookie, a missing cookie and an invalid/expired cookie. Verify the resolved
identity and then test role and ownership denials separately. A `...ByUser` helper writes trusted user metadata and
bypasses this entire credential-establishment step; passing those tests alone does not prove browser login works.

Use `/docs/sdk/testing/http-authentication` for fixture patterns and
`/docs/sdk/authentication/local` for the local IDP. The session endpoint and served OpenAPI must describe the cookie
actually used. Authenticate the WebSocket opening handshake through the same session path; subsequent frames
reuse the established session identity.

## API clients

A bearer-token API is a separate credential flow. Use the existing IDP client's validation facilities and the
configured issuer, audience and token-use contract; do not copy a browser session into a bearer parser. Follow
`/docs/sdk/authentication/client-lifecycle` before adding that flow. Add a second mechanism only when the product
needs it, with its own raw-credential tests and published authentication scheme.
