# Contributing

Thanks for helping build Black Marlin.

## Layout

| Folder | What | Tooling |
| --- | --- | --- |
| `framework/` | Java 25 framework modules | Gradle (`./gradlew build`) |
| `examples/` | Example apps | Gradle |
| `cli/` | The `marlin` CLI | Rust (`cargo test`) |
| `docs-site/` | Documentation site | Docusaurus (`npm start`) |
| `docs/` | Vision, ADRs, brand | Markdown |
| `scripts/` | End-to-end checks | `scripts/e2e-generated-app.sh` creates apps with the CLI and runs their tests |

## Before you start

- **Small fixes** (a bug, a typo, a missing test): open a pull request.
- **Anything that changes behaviour or adds a feature:** open an issue or a discussion first, or
  propose an ADR in `docs/adr`. A maintainer replies with whether it fits and how, so nobody
  spends a week on a pull request that can't be merged.
- **New here?** Issues labelled `good first issue` are small, self-contained and have a way to
  check the result.

We aim to reply to new issues and pull requests within two working days.

## Rules

- Read [docs/01-vision.md](docs/01-vision.md) first. A feature enters the core only if most apps
  need it and it justifies its startup and memory cost.
- Final Java features only, no preview APIs in framework code (ADR 0005).
- No reflection, scanning or proxies in wiring (ADR 0002).
- Error messages name the fix.
- Record significant decisions as ADRs in `docs/adr`.
- Apache 2.0. By contributing you agree your work is licensed under it.

## Trying a change in a generated app

```bash
./gradlew publishToMavenLocal
(cd cli && cargo install --path .)    # this checkout's marlin, in ~/.cargo/bin
cd /tmp && MARLIN_MAVEN_LOCAL=1 marlin new try-it
```

`MARLIN_MAVEN_LOCAL=1` makes the new app read the framework from Maven Local before Maven
Central. `scripts/e2e-generated-app.sh` does the same for every layout and capability. Releases
follow [RELEASING.md](RELEASING.md).

## Sign your commits

Every commit needs a `Signed-off-by` line, which says you wrote the change or have the right to
submit it under the project's license ([Developer Certificate of Origin](https://developercertificate.org)).
`git commit -s` adds it.

## AI-assisted contributions

You may use AI tools. You're still the author:

- Understand every line you submit, and be able to explain it in review.
- Run the tests and the checks above yourself; don't submit what you haven't run.
- Say in the pull request which parts an AI tool wrote.

Pull requests that look generated and unchecked (code that doesn't build, tests that don't test,
descriptions that don't match the change) are closed without a full review.

## Review and merging

`main` is protected: every change arrives by pull request, with the checks passing and a
maintainer's approval, and CODEOWNERS' approval for the areas listed there. Maintainers merge.
How people become triagers and maintainers is in [GOVERNANCE.md](GOVERNANCE.md).

## Conduct and security

Follow the [code of conduct](CODE_OF_CONDUCT.md). Report security problems privately, as
[SECURITY.md](SECURITY.md) describes, not in an issue.
