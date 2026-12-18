# Security policy

## Reporting a vulnerability

Please don't open a public issue for a security problem.

- Report it privately on GitHub: **Security → Report a vulnerability** in this repository.
- Or email **security@blackmarlin.dev**.

Include what you found, the versions affected, and steps or code that show it. We reply within
3 working days, agree a fix and a disclosure date with you, and credit you in the advisory unless
you'd rather not be named.

## Supported versions

Black Marlin is before 1.0. Security fixes go into the latest 0.x release only.

| Version | Supported |
| --- | --- |
| 0.1.x | Yes |

## Scope

The framework modules (`dev.blackmarlin:*`), the `marlin` CLI, the install script, and the files
`marlin new` and `marlin add` generate. Problems in an app built with Black Marlin belong to that
app, unless the framework or the generated code caused them.
