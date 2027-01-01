# Releasing

A release publishes the framework to Maven Central, the `marlin` CLI to GitHub Releases, Homebrew
and crates.io, all at the same version. Pushing a `v*` tag runs `.github/workflows/release.yml`.

## One-time setup

| What | Where |
| --- | --- |
| The `dev.blackmarlin` namespace, verified with a DNS TXT record on blackmarlin.dev | [central.sonatype.com](https://central.sonatype.com) → Namespaces |
| A Central Portal user token | central.sonatype.com → Account → Generate User Token |
| A GPG key for signing, published to `keys.openpgp.org` | `gpg --full-generate-key`, then `gpg --keyserver keys.openpgp.org --send-keys KEYID` |
| The `blackmarlin-dev/homebrew-tap` repository, empty, public | GitHub |
| A fine-grained token that can write to `homebrew-tap` (Contents: read and write) | GitHub → Settings → Developer settings |
| A crates.io token scoped to publishing `marlin-cli` | crates.io → Account Settings → API Tokens |
| GitHub Pages from Actions, custom domain `blackmarlin.dev` (the landing page), HTTPS enforced | Repository → Settings → Pages |
| The `blackmarlin-dev/docs` repository, with Pages from its `main` branch, custom domain `docs.blackmarlin.dev`, HTTPS enforced | GitHub |
| A fine-grained token with Contents read and write on `blackmarlin-dev/docs` only, in this repository's `DOCS_DEPLOY_TOKEN` secret (the enterprise turns deploy keys off) | GitHub → Settings → Developer settings |
| DNS: `blackmarlin.dev` A/AAAA records and `docs` CNAME `blackmarlin-dev.github.io`, not proxied | Cloudflare |
| Private vulnerability reporting | Repository → Settings → Code security |

In the repository, create an environment named `release` (Settings → Environments), limit it to
tags matching `v*`, add yourself as a required reviewer, and add these secrets to it:

| Secret | Value |
| --- | --- |
| `CENTRAL_USERNAME`, `CENTRAL_PASSWORD` | The Central Portal token's two parts |
| `SIGNING_KEY` | `gpg --armor --export-secret-keys KEYID` |
| `SIGNING_PASSWORD` | The key's passphrase |
| `HOMEBREW_TAP_TOKEN` | The `homebrew-tap` token |
| `CARGO_REGISTRY_TOKEN` | The crates.io token |

Set the repository variable `CENTRAL_PUBLISHING_TYPE` to `AUTOMATIC` once a release has gone
through cleanly. Until then, each deployment waits in the Central Portal for you to press
Publish.

## Each release

1. Set the version in `gradle.properties` (`version=`) and `cli/Cargo.toml`, then run
   `cd cli && cargo test` (a test checks they match) to update `Cargo.lock`.
2. In `CHANGELOG.md`, change the version's heading from `(unreleased)` to the date.
3. Run `./gradlew build` and `scripts/e2e-generated-app.sh`, commit, and push to `main`.
4. `git tag -s v0.1.0 -m "Black Marlin 0.1.0"` and `git push origin v0.1.0`.
5. Approve the `release` environment when the workflow asks. With `USER_MANAGED`, open the
   Central Portal's deployments page and press Publish once it says validated.

Maven Central search shows a new version within a few hours; Gradle can resolve it sooner.
Versions on Maven Central and crates.io can't be deleted or replaced. A broken release is fixed
with the next patch version.
