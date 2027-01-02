---
title: For companies
---

# Black Marlin for companies

What a team evaluating Black Marlin for production usually asks, answered in one place.

## License

Apache License 2.0, for the framework, the `marlin` CLI and the code `marlin new` and `marlin add`
generate. Use it in commercial products, change it, and ship it without publishing your code. The
generated code in your project is yours.

## Versions and upgrades

- One version number covers the framework modules, the BOM (`dev.blackmarlin:marlin-bom`) and the
  CLI, and they're released together.
- [Semantic versioning](https://semver.org). Before 1.0, a minor version (0.2, 0.3) may change
  APIs. Each change that needs work on your side is marked **Breaking** in the
  [changelog](https://github.com/blackmarlin-dev/black-marlin/blob/main/CHANGELOG.md), with what
  to change.
- Generated apps pin the version in `build.gradle.kts` (`val marlinVersion = "..."`). Nothing
  upgrades by itself.

## Security

- Report vulnerabilities privately, as the
  [security policy](https://github.com/blackmarlin-dev/black-marlin/blob/main/SECURITY.md)
  describes. Before 1.0, fixes go into the latest 0.x release.
- Routes are denied by default: each one states who may call it, and the build fails when one
  doesn't (ADR 0015).
- HTTP is parsed by [Helidon WebServer](https://helidon.io), a production server maintained by
  Oracle. Black Marlin doesn't parse HTTP itself.
- Both engines pass a suite of hostile requests in `tests/engines` (malformed requests, request
  smuggling, oversized and slow requests, paths that pass for others), and the server's limits are
  [documented settings](../fundamentals/servers.md#limits) (ADR 0044). The parsers Black Marlin has above
  the socket are fuzzed on every build and nightly. Planned before 1.0: an independent review of
  the request path.

## What you install, and how to check it

| Part | From | Checked by |
| --- | --- | --- |
| Framework modules | Maven Central, `dev.blackmarlin:*` | GPG signatures on every artifact |
| `marlin` CLI | GitHub Releases, Homebrew (`blackmarlin-dev/tap`), crates.io (`marlin-cli`) | SHA-256 checksums published with each release; the install script checks them |

Releases are built and published by the project's release workflow from a version tag, not from
a developer's machine.

## What it runs on

| | |
| --- | --- |
| Java | 25 or later. The framework uses final language features only, no preview APIs |
| HTTP server | Helidon WebServer 4 (the default), or the JDK's built-in server for tests and small tools |
| Database | PostgreSQL. Tests use `postgres:17-alpine` unless `marlin.test.postgres.image` names another; the schema check follows that, then your compose file |
| Deployment | Any JVM host. `marlin add docker` and `marlin add kubernetes` write the files |

## Governance

The project is led by SAULTECH SOLUTION NIG LTD, with decisions recorded as architecture decision
records in the repository. Contributors can become triagers and maintainers as
[GOVERNANCE.md](https://github.com/blackmarlin-dev/black-marlin/blob/main/GOVERNANCE.md)
describes.

## Using Black Marlin at your company

If you're running Black Marlin, or evaluating it for a real service, say so in
[GitHub Discussions](https://github.com/blackmarlin-dev/black-marlin/discussions). Early adopters
get direct help from the maintainers, and their feedback shapes the roadmap.
