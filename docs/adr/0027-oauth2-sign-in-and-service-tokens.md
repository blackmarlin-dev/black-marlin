# 0027. OAuth2: sign-in with providers, and tokens for calls between services

**Status:** accepted · **Date:** 2026-12-19

## Context
Marlin apps already accept tokens from an identity provider: `JwtAuthenticator` discovers an OIDC
issuer's keys and checks `iss`, `aud` and `exp` (ADR 0015, S4). Two OAuth2 jobs are still each
app's to write:

- **"Sign in with Google / GitHub / Microsoft"** for apps that keep their own accounts
  (marlin-accounts). Done by hand, this is where apps go wrong: a missing `state` (login CSRF), no
  PKCE, an ID token whose signature, `aud` or `nonce` isn't checked, tokens put in a redirect URL,
  or an account taken over because a provider's unverified email matched it.
- **Calling another service with a token** from the client credentials grant, fetched, cached and
  refreshed before it expires, through Keycloak, Auth0, Entra ID, Cognito or Okta.

What others do: Spring Security's `oauth2Login` and `oauth2Client` cover both, with a lot of
configuration classes. Passport.js and Auth.js have a strategy per provider. Quarkus OIDC does
both, tied to its own config model.

## Decision

### O1. Signing in with a provider (marlin-oauth2)
```yaml
marlin:
  oauth2:
    providers:
      google:
        client-id: ${GOOGLE_CLIENT_ID}
        client-secret: ${GOOGLE_CLIENT_SECRET}
      github:
        client-id: ${GITHUB_CLIENT_ID}
        client-secret: ${GITHUB_CLIENT_SECRET}
    redirect-to: https://app.acme.dev/signed-in   # where the browser lands afterwards
```
- **Providers:** `google`, `microsoft`, `apple`, `gitlab` and any OIDC issuer (`issuer-uri`,
  through discovery), and `github`, which isn't OIDC and is read through its API. A provider is
  on when its `client-id` is set.
- **The flow is authorization code with PKCE (S256), `state` and, for OIDC, `nonce`**, whatever
  the provider. `GET /auth/oauth2/{provider}` redirects; the state, verifier, nonce and return
  path ride in a short-lived, encrypted, `HttpOnly` cookie, so no server state is needed and any
  instance can take the callback. `GET /auth/oauth2/{provider}/callback` checks `state`,
  exchanges the code, and verifies the ID token with the JWKS code `JwtAuthenticator` already
  has: signature, `iss`, `aud`, `exp` and `nonce`.
- **Accounts:** a provider identity (`provider`, `subject`) is linked to one marlin-accounts
  account in `marlin_external_identities`. The first sign-in creates an account with no password.
  **An existing account is never linked by email alone,** since whoever registered that email
  first may not own it: the answer says to sign in with the password and link the provider from
  the account (`POST /auth/me/identities/{provider}`, which runs the same flow). Emails the
  provider doesn't mark verified aren't used at all.
- **Then it's an ordinary sign-in:** a browser gets the session cookie; an account with a second
  factor gets the challenge of ADR 0026 (the provider's own MFA isn't assumed). Mobile apps and
  SPAs on another origin get a one-time code in the `redirect-to` URL, exchanged with
  `POST /auth/oauth2/token` for tokens, so tokens never appear in a URL.
- Redirect targets are checked against `redirect-to` and `marlin.oauth2.allowed-redirects`, so the
  flow can't be used as an open redirect.
- `marlin add oauth2` adds the module, the config, the routes to `AccountsController` and a test
  against a stub provider. `StubOidcProvider` in marlin-testing plays any provider in tests.

### O2. Tokens for calls between services (marlin-client)
```yaml
marlin:
  clients:
    billing:
      url: https://billing.internal
      oauth2:
        token-uri: https://id.acme.dev/oauth/token   # or issuer-uri, discovered
        client-id: orders-api
        client-secret: ${BILLING_CLIENT_SECRET}
        scope: invoices:write
        audience: billing-api                         # for providers that want it
```
- A generated `@HttpClient("billing")` or an `Http` sends `Authorization: Bearer` with a token
  from the client credentials grant. Tokens are cached per client until a minute before
  `expires_in`, fetched by one caller while others wait, and fetched again on a 401 once.
- The secret can be `client_secret_basic` (default), `client_secret_post`, or `private_key_jwt`
  (`private-key`, RFC 7523) for providers that disallow shared secrets.
- `OAuth2Tokens` is usable on its own, for non-HTTP calls such as a gRPC channel later.
- The secret rotates like other credentials (ADR 0024): the cached token is dropped.

## As built
- **O1** is `framework/marlin-oauth2`: `OAuth2Provider` (presets for `google`, `microsoft` with
  `tenant`, `gitlab` and `github`; any other name needs `issuer-uri`), `OAuth2SignIn`
  (`start`, `callback`, `exchange`, `linkUrl`, `identities`, `unlink`), and
  `DatabaseExternalIdentityStore` and `InMemoryExternalIdentityStore` with the
  `marlin_external_identities` table (`marlin_oauth2.sql`). An account has at most one identity per
  provider.
- **Apple isn't built.** It signs its client secret as an ES256 JWT and posts the callback
  (`response_mode=form_post`), which needs a `SameSite=None` flow cookie. Configuring `apple` stops
  startup saying so; it's listed under Later in the roadmap.
- The flow cookie is `__Host-oauth2` (or `oauth2` when `marlin.sessions.secure` is false), AES-GCM
  with a key derived from `auth.jwt-secret` by HMAC, and lasts 10 minutes. The callback always
  redirects: failures land on the return address with `?error=`, and each is an `oauth2.sign-in`
  audit event with the reason.
- The ID token goes through `JwtAuthenticator.verify` (new: it returns the claims of a token
  that passes), built on the provider's `jwks_uri` with the client id as audience. The issuer is
  checked separately, because Microsoft's discovery names `{tenantid}`, filled from the token's
  `tid`, and Google's tokens may say `accounts.google.com` without the scheme. Several audiences
  need `azp` to be the client.
- The one-time exchange code (`mode=code`, a minute) and the link ticket (five minutes) are kept
  in the `OneTimeCodeStore` of ADR 0026, under purposes `oauth2-exchange` and `oauth2-link`, keyed
  by their SHA-256. `consume` makes each work once.
- `return_to` is allowed when it's a path on this site (not `//`), or has the scheme and
  authority of `redirect-to` or an `allowed-redirects` entry and a path under its path. User info
  and backslashes are refused. Custom schemes such as `com.acme.app:/oauth` work for mobile apps.
- marlin-accounts gained `registerWithoutPassword`, `hasPassword`, `findByEmail` and `signInVia`
  (tokens or a session, or the second-factor challenge). Password sign-in to an account without a
  password is checked against the decoy hash, then counts as a wrong password. A provider
  sign-in's `amr` is `["fed"]`; the challenge records that, so after a second factor it's
  `["fed", "otp", "mfa"]` rather than claiming a password.
- `Context.redirect(location)` sends a 302 with `Cache-Control: no-store`.
- `marlin.oauth2.sign-up: false` lets in linked identities only. `callback-path` and `start-path`
  follow a controller moved off `/auth/oauth2`.
- `StubOidcProvider` in marlin-testing serves discovery, JWKS and a token endpoint that checks the
  code, client, redirect URI and PKCE verifier, and signs RS256 ID tokens. Its `approve(url, user)`
  and `deny(url)` play the user.
- `marlin add oauth2` needs accounts. It writes the migration, `accounts/OAuth2Module`,
  `OAuth2Controller` and `OAuth2ControllerTest`, and the settings with `GOOGLE_*` and `GITHUB_*` in
  `.env.example`.
- **O2** is `OAuth2Tokens` in marlin-client, as decided: `client_secret_basic`,
  `client_secret_post` or `private_key_jwt` (RS256, or ES256 for an EC key). Tokens that live
  under two minutes are refreshed halfway. `oauth2` with `token` or `username` stops startup.

## Not doing
- **Being an authorization server** for third-party apps (consent screens, dynamic client
  registration). Keycloak, Ory, Zitadel and the cloud providers do it well; Marlin apps accept
  their tokens. Issued API keys (S5) cover most first-party machine clients.
- **Token exchange (RFC 8693)** to call another service on a user's behalf. `forward-authorization`
  covers the common case; it can follow behind the same `oauth2` client settings.
- **Opaque token introspection (RFC 7662).** Providers that issue JWTs are covered; it can
  follow as another `Authenticator`.
- **SAML.**

## Consequences
- marlin-oauth2 depends on marlin-accounts and marlin-security; marlin-client gains a token
  fetcher with no new dependency.
- Accounts can exist without a password; password sign-in answers as for a wrong password, and
  the account can add one with a reset flow the app builds on `OneTimeCodes`.
