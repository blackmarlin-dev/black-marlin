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

## Typed config records

Declare the keys a feature reads as a record, and ask for it in a constructor:

```java
/**
 * Settings for the payment gateway.
 *
 * @param gatewayUrl where payments are sent
 * @param timeout    how long to wait for the gateway
 */
@Config("payments")
public record PaymentsConfig(
    URI gatewayUrl,
    @Default("10s") Duration timeout,
    @Default("3") @Min(1) int retries,
    Optional<String> region,
    List<String> currencies,
    Map<String, String> headers,
    Retry retry) {

    public record Retry(@Default("2") int attempts, @Default("1s") Duration backoff) {}
}

@Injectable
public class PaymentsClient {
    public PaymentsClient(PaymentsConfig config) { ... }
}
```

```yaml
payments:
  gateway-url: https://pay.example.com
  currencies: [EUR, USD]
  headers:
    X-Shop: north
  retry:
    attempts: 5
```

- **Keys are component names in kebab case** under the prefix: `gatewayUrl` is
  `payments.gateway-url`, and a nested record adds its own level (`payments.retry.attempts`).
- **Any key can come from the environment**, even with no YAML line: `PAYMENTS_GATEWAY_URL`.
  A list can be one comma-separated value: `PAYMENTS_CURRENCIES=EUR,USD`.
- **Components are required** unless they're `Optional`, a list, set or map (empty when not set),
  a nested record, or have `@Default`. The build checks each default converts.
- **Types:** `String`, `int`, `long`, `double`, `boolean` (or their boxes), `BigDecimal`, enums
  (written as `test-only` for `TEST_ONLY`), `Duration` (`500ms`, `10s`, `2m`, `1h` or `PT10S`),
  `URI`, `Path`, `LocalTime`, `ZoneId`, and `Optional`, `List`, `Set` or `Map<String, ...>` of
  those. Anything else fails the build and lists these.
- **Validation annotations** work as they do on request bodies: `@Min`, `@Max`, `@Pattern`,
  `@NotBlank`, `@Email`, `@Size` and the rest.
- **No module lists the record.** The generated reader, `PaymentsConfig_Config`, is plain Java
  you can open. The record is read once, the first time a constructor asks for it.

### Mistakes stop startup, all at once

```text
PaymentsConfig (payments.*) has 3 problems:
  - payments.gateway-url is missing. Set it in application.yml, or set PAYMENTS_GATEWAY_URL.
  - payments.timeout must be a duration such as 500ms, 10s, 2m or PT10S, but is 'soon' (from application-prod.yml).
  - payments.gatway-url isn't a key of PaymentsConfig (from application-prod.yml). Did you mean payments.gateway-url?
```

A key under `payments.` that the record doesn't read is an error, so a typo can't silently leave
a default in place. Tests start the app, so a mistake in `application.yml` or
`application-test.yml` fails them.

### Checking other profiles

```bash
marlin config check --profile prod            # unknown keys and values that don't convert
marlin config check --profile prod --strict   # also: required keys nothing sets here
```

`marlin build` runs the first check for `application.yml` and each profile file, so a typo in
`application-prod.yml` fails the build rather than the deployment. Run the `--strict` form where
the deployment's environment is present. `marlin config` lists each record's keys with their
values and sources, and the Dev UI shows them under **Typed config**.

In tests, replace a record like any provider:
`TestApp.builder(AppModule.class).property("payments.retries", "1")`, or
`.override(PaymentsConfig.class, new PaymentsConfig(...))`.

## Changing values while the app runs

A record is read once. To let a value change without a restart, hold it in `Live<T>`:

```java
@Config("users")
public record UsersConfig(@Default("1000") @Min(1) Live<Integer> maxUsers, List<String> blockedDomains) {}

if (count >= config.maxUsers().get()) { ... }               // always the current value
config.maxUsers().onChange(max -> log.info("cap is now " + max));
```

`Live<T>` holds one value, a list, a set or a map. It can't hold a nested record: make the record's
components `Live` instead, so each one says whether it can change.

### What starts a reload

- **A file changes in `./config`**, or in a folder listed in `marlin.config.watch`. Kubernetes
  updates mounted ConfigMaps and Secrets in place, so listing their mount paths is enough. Changes
  are batched for `marlin.config.reload.settle` (500ms). Set `marlin.config.reload.watch: false`
  to turn watching off.
- **`ConfigReloader.reload()`** on this instance, or the **Reload config** button in the Dev UI.
- **`ConfigReloader.reloadEverywhere()`** asks every instance to reload, through the app's
  broadcast (Redis when `marlin-redis` is installed).

### All or nothing

A reload reads every source again, then reads every `@Config` record with the same checks as
startup. If any record fails, nothing changes, and the reason is logged and audited:

```text
Config reload (a change to config/application.yml) rejected; nothing changed and v2 stays in effect:
UsersConfig (users.*) has 1 problem:
  - users.max-users must be a whole number, but is 'none' (from config/application.yml).
```

Otherwise every `Live` value changes together, then their `onChange` listeners run. A changed key
that only a plain component reads can't take effect until a restart. The reload logs it as a
warning, the Dev UI shows it above the Typed config table, and `/health` lists it under
`config.restartRequired` where health details are shown (dev, test, or
`marlin.health.details: true`). The `config` check joins `/health` once a reload has changed
something.

Each reload that changes something gets a version. It's logged under `dev.blackmarlin.config`
and audited as `config.change` with the changed keys and a short hash of each new value, never
the value itself. `ConfigReloader` also has `version()`, `history()` (the last 20 changes),
`restartRequired()` and `rollback()`. A rollback holds until the next reload, so fix the files
too.

`marlin config` marks live keys, and the Dev UI tags them **live**.

## Reading keys directly

Framework modules, and code that needs a key once, can read `Config` directly:

```java
@Provides
static PaymentsClient paymentsClient(Config config) {
    return new PaymentsClient(config.require("payments.url"), config.getDuration("payments.timeout", Duration.ofSeconds(5)));
}
```

Prefer a record: direct reads aren't listed by `marlin config`, and their typos aren't caught.
