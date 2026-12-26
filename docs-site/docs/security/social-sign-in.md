---
title: OAuth2 and OpenID Connect sign-in
sidebar_label: OAuth2 and OIDC sign-in
---

# OAuth2 and OpenID Connect sign-in

`marlin add oauth2` (after `marlin add accounts`) adds `marlin-oauth2`: users sign in with an
identity provider and get an ordinary marlin-accounts sign-in. Turn a provider on by setting its
client id and secret from the provider's developer console:

```yaml
marlin:
  oauth2:
    base-url: ${OAUTH2_BASE_URL:http://localhost:6275}   # this API's public address
    redirect-to: https://app.acme.dev/signed-in           # where browsers land afterwards
    allowed-redirects: https://app.acme.dev/,com.acme.app:/oauth
    providers:
      google:
        client-id: ${GOOGLE_CLIENT_ID:}
        client-secret: ${GOOGLE_CLIENT_SECRET:}
      github:
        client-id: ${GITHUB_CLIENT_ID:}
        client-secret: ${GITHUB_CLIENT_SECRET:}
      keycloak:                                             # any OpenID Connect provider
        issuer-uri: https://id.acme.dev/realms/acme
        client-id: acme-web
        client-secret: ${KEYCLOAK_CLIENT_SECRET:}
```

`google`, `microsoft` (with `tenant`, default `common`), `gitlab` and `github` know their
endpoints; any other name needs `issuer-uri`, whose discovery document gives the rest. Register
`<base-url>/auth/oauth2/<provider>/callback` as the redirect URI at each provider. Sign in with
Apple isn't supported yet.

| Route | Does |
| --- | --- |
| `GET /auth/oauth2` | The providers that are on, to show buttons for |
| `GET /auth/oauth2/{provider}` | Sends the browser to the provider; link a sign-in button here |
| `GET /auth/oauth2/{provider}/callback` | Where the provider sends the browser back |
| `POST /auth/oauth2/token` | Swaps the one-time `code` of `mode=code` for tokens |
| `GET /auth/me/identities` | The providers linked to the signed-in account |
| `POST /auth/me/identities/{provider}` | Returns a `url` that links the provider to the account |
| `DELETE /auth/me/identities/{provider}` | Unlinks it; 409 when it's the only way into the account |

**Each sign-in uses the authorization code flow with PKCE, `state` and `nonce`.** The flow's
secrets ride in a 10-minute encrypted `HttpOnly` cookie (its key comes from `auth.jwt-secret`),
so any instance can take the callback. The callback checks `state`, exchanges the code, and checks
the ID token's signature, issuer, audience, expiry and nonce. GitHub isn't OpenID Connect, so its
user API is read with the access token instead.

**Where the browser lands.** Pages on this API's site get the session cookie and land on
`redirect-to`. Single-page apps on another origin and mobile apps start with
`?mode=code&return_to=<address>` and land with `?code=`, which they post to
`/auth/oauth2/token` within a minute for tokens. Tokens never appear in a URL. `return_to` must
be under `redirect-to` or one of `allowed-redirects`, or a path on this site, so the flow can't
send users to another site. An account with a second factor lands with
`?second_factor=<challenge>&methods=...` instead (or gets the challenge from
`/auth/oauth2/token`), and finishes as a password sign-in does. The provider's own second factor
isn't assumed. Tokens from a provider sign-in carry `amr: ["fed"]`.

**Accounts.** Each provider identity is linked to one account in `marlin_external_identities`.
The first sign-in creates an account without a password. **An existing account is never linked
by its email alone**, because whoever registered that email first may not own it: the browser
lands with `?error=account_exists`. The user signs in with the password, then
`POST /auth/me/identities/{provider}` returns a link address on this API. Opening it within five
minutes runs the same flow and links the provider. The address works once. Emails the provider
doesn't mark verified aren't used at all: `email_verified`, Microsoft's `xms_edov` (an optional
claim to turn on in the app registration) or GitHub's primary verified email. Set
`marlin.oauth2.sign-up: false` to let in linked identities only.

Failures land on the return address with `?error=`: `access_denied` (the user declined),
`account_exists`, `no_verified_email`, `no_account` (sign-up is off), `identity_taken` (linked to
another account), `already_linked` (the account has another identity at that provider), `locked`
or `sign_in_failed`. Each one is an `oauth2.sign-in` audit event with the reason.

Test sign-ins with `StubOidcProvider` from marlin-testing, which checks PKCE and signs ID tokens
like a real provider. The generated `OAuth2ControllerTest` shows how.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `spring-boot-starter-oauth2-client` | `@nestjs/passport` with `passport-google-oauth20`, `passport-github2` | `marlin add oauth2` |
| `spring.security.oauth2.client.registration.google.client-id` | The strategy's `clientID` | `marlin.oauth2.providers.google.client-id` |
| `provider.keycloak.issuer-uri` | `passport-openidconnect` | `marlin.oauth2.providers.keycloak.issuer-uri` |
| `oauth2Login()` with a session | Your own session or token after `validate` | An ordinary marlin-accounts sign-in: a session, or tokens with `mode=code` |
| Linking identities to users: yours to write | Yours to write | `marlin_external_identities`, never linked by email alone |

## Related pages

- [Accounts and sessions](accounts.md): the sign-in a provider's sign-in becomes
- [MFA](second-factors.md): a second factor after a provider's sign-in
- [Authentication](sign-in.md): accepting tokens an identity provider issues to your frontend
- [Audit events](audit-events.md): `oauth2.sign-in` with each failure's reason
