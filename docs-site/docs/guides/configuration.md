---
title: Configuration, profiles and .env
---

# Configuration, profiles and .env

## Profiles

`application.yml` always loads first. Each profile file overrides only the keys it contains, in
the order given.

| Command | Files loaded |
| --- | --- |
| `marlin start` | `application.yml` |
| `marlin start dev` | `application.yml`, `application-dev.yml` |
| `marlin start prod,eu` | `application.yml`, `application-prod.yml`, `application-eu.yml` |

A profile without a file stops startup and lists the profiles that exist. Without the CLI, select
profiles with `MARLIN_PROFILE=prod` or `--profile=prod`.

## .env

Marlin reads `.env`, then `.env.<profile>`, with no extra library. Use the values as placeholders:

```yaml
db:
  url: ${DB_URL}
  pool-size: ${DB_POOL_SIZE:10}
```

A placeholder without a default that isn't set stops startup with a message naming the variable.
Real environment variables always win over `.env`. Keep `.env` out of git; `marlin doctor` warns
if it's tracked.

## Precedence

Lowest to highest: built-in defaults, `application.yml`, profile files, `.env` files, environment
variables, command-line flags (`--marlin.server.port=9000`). A key like `marlin.server.port` is
overridden by the variable `MARLIN_SERVER_PORT`.

```bash
marlin config prod      # each effective value and where it came from (secrets masked)
```

## Reading config

```java
@Provides
static PaymentsClient paymentsClient(Config config) {
    return new PaymentsClient(config.require("payments.url"), config.getDuration("payments.timeout", Duration.ofSeconds(5)));
}
```

Typed `@Config` records validated at build time are planned.
