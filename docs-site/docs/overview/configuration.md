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

To read other files, list them in `marlin.config.env-files`. Later files win, and `{profile}`
repeats an entry for each active profile:

```yaml
marlin:
  config:
    env-files: [.env, .env.local, ".env.{profile}"]   # the default is [.env, ".env.{profile}"]
```

In a container, the platform sets the variables, so production can read no `.env` file at all:

```yaml
# application-prod.yml
marlin:
  config:
    env-files: []
```

## More YAML files

`marlin.config.import` adds YAML files after `application.yml` and the profile files, such as one
file per module or a file the deployment mounts:

```yaml
marlin:
  config:
    import:
      - config/payments.yml                    # from the working directory
      - classpath:orders.yml                   # from src/main/resources
      - "optional:config/payments-{profile}.yml"
      - optional:/etc/shop/overrides.yml       # skipped when it isn't there
```

- Each file overrides the files before it. Environment variables and flags still win.
- A missing file stops startup, naming the path, unless the entry starts with `optional:`.
- The list can also come from `MARLIN_CONFIG_IMPORT=/etc/shop/overrides.yml` or
  `--marlin.config.import=...`. An imported file can't import more files.
- `marlin config` names the file each value came from.

A list in a later file replaces the list before it rather than merging item by item:
`currencies: [NGN]` in `application-prod.yml` leaves one currency, and `currencies: []` leaves
none.

## Precedence

Lowest to highest: built-in defaults, `application.yml`, profile files,
[imported files](#more-yaml-files), [secrets](#secrets), `.env` files, environment variables,
command-line flags (`--marlin.server.port=9000`). A key like `marlin.server.port` is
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
- **Any provider can ask for it**, unless a module scopes it (below). The generated reader,
  `PaymentsConfig_Config`, is plain Java you can open. The record is read once, the first time a
  constructor asks for it.

### Config scoped to a module

In an app with several modules, list a record in a module's `config` so only that module can
read it, as NestJS's `ConfigModule.forFeature` does:

```java
@Module(
    providers = PaymentsService.class,
    config = PaymentsConfig.class,
    exports = PaymentsService.class
)
public final class PaymentsModule {}
```

A provider in another module that asks for `PaymentsConfig` fails the build:

```
OrdersService asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in
PaymentsModule, or add PaymentsConfig to PaymentsModule's exports and import PaymentsModule into OrdersModule.
```

- **Share it like a provider:** add the record to `exports` too, and modules that import
  `PaymentsModule` can ask for it.
- **One owner:** a record in two modules' `config` fails the build. Keep it in one, export it,
  and import that module.
- **Keys don't change:** `payments.gateway-url` is still `PAYMENTS_GATEWAY_URL`. Scoping decides
  who can inject the record, not what its keys are called.
- **Records no module lists** can be asked for anywhere, as before.

`marlin config`, `marlin explain PaymentsModule` and the Dev UI's Typed config section show which
module a record belongs to.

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
marlin config check --profile prod                               # unknown keys and values that don't convert
marlin config check --profile prod --strict                      # also: start the app in check-only mode
marlin config check --profile prod --strict --env-file prod.env  # with the deployment's variables
```

`marlin build` runs the first check for `application.yml` and each profile file, so a typo in
`application-prod.yml` fails the build rather than the deployment.

`--strict` builds the app and starts it with `--marlin.config.check=true`. It does what startup
does up to the port: it loads config, decrypts `secrets-prod.yml`, reads the secret stores, wires
the modules so every `@Config` record they use is read, and installs features. Then it exits, before
migrations, `onStart` and the port. A required key nothing sets, a store it can't reach or a
secret it can't decrypt fails the pipeline with the same message startup would print:

```text
Config check failed: startup would stop with:
  Vault refused to read secret/payments (403). Give the token's policy `read` on secret/data/payments, or fix
  marlin.secrets.vault.paths.
```

When it passes, it lists the records it read and how many secrets came from each source. It
never shows their values. Run it in CI with the deployment's credentials, or pass
`--env-file` with the variables the deployment sets. Those variables win over `.env` and the
shell's environment. `marlin config` lists each record's keys with their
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

## Secrets

Read a password, API key or signing key as a `Secret`:

```java
@Config("payments")
public record PaymentsConfig(URI gatewayUrl, Secret apiKey, Optional<Secret> previousApiKey) {}

request.header("Authorization", "Bearer " + config.apiKey().reveal());
```

A `Secret` prints, logs and serializes as `******`. `marlin config`, the Dev UI and startup errors
mask its key, whatever the key's name, and reload audits record that it changed but no hash of
it. Call `reveal()` where the value is used. A `Secret` can't have a `@Default`, because the
build would then hold the secret; use `Optional<Secret>` when it may be missing.

Secrets come from the places below. They sit above the YAML files and below `.env`, environment
variables and flags, so a deployment can still override one. Values from a secret source are
masked too, and taken as written: `${...}` in a password isn't a placeholder.

### Secret files

Docker and Kubernetes mount secrets as one file per value. Marlin reads `/run/secrets` when it
exists, or the folders in `marlin.secrets.dirs`:

```yaml
marlin:
  secrets:
    dirs: [/var/run/payments-secrets]
```

A file named like a key (`payments.api-key`) sets that key. Any other name is matched like an
environment variable: `PAYMENTS_API_KEY` or `payments_api_key`. One trailing newline is dropped.
The folders are watched, so when Kubernetes updates a mounted Secret, the next reload picks it up.

### Encrypted in git

`marlin add secrets` installs `marlin-secrets`. It keeps secrets in the repository, encrypted with
[age](https://age-encryption.org), one file per profile:

```bash
marlin secrets init --profile prod                      # this machine's prod key, and secrets-prod.yml
marlin secrets set payments.api-key --profile prod      # prompts for the value; never put it on the command line
marlin secrets set signing.key --profile prod --from-file private.pem
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod   # 32 random bytes, base64
marlin secrets list --profile prod                      # keys and who can read them, never values
```

```yaml
# src/main/resources/secrets-prod.yml
recipients:
  - age1ql3z7hjy54pw3hyww5ayyfg7zqgvc7w3j2elw8zmrj2kg5sfn9aqmcac8p
secrets:
  payments.api-key: |
    -----BEGIN AGE ENCRYPTED FILE-----
    YWdlLWVuY3J5cHRpb24ub3JnL3YxCi0+IFgyNTUxOSBC...
    -----END AGE ENCRYPTED FILE-----
```

- **Key names are plain text**, so a diff shows which secrets changed. Values need a private key.
- **Setting a value needs only the public keys**, so anyone on the team can add a production
  secret without being able to read the others.
- **The private key stays out of git.** `init` saves it in `.marlin/keys/prod.key` (git ignores
  `.marlin/keys/`), mode 600. Keep a copy in your password manager.
- **The deployment gets the private key** as `MARLIN_SECRETS_KEY`, from your platform's secret
  store or CI secrets, or as a file named by `marlin.secrets.key-file`. That one value unlocks
  every other secret of the profile. Locally, the app reads `.marlin/keys/<profile>.key`.
- **More readers.** A teammate runs `marlin secrets init --profile prod` to make their own key, and
  someone who can already read the file runs `marlin secrets add-recipient age1... --profile prod`,
  which encrypts every value again for both keys. To revoke a key, remove it from `recipients`,
  set each value again, and change the secrets themselves: the old key could read them.

The file is packaged with the app like `application-prod.yml`, so the image needs nothing else.
Startup fails with the fix when the key is missing or wrong, or when the file is there but
`marlin-secrets` isn't. `marlin config prod` shows the encrypted keys as set, and
`marlin config check --profile prod --strict` decrypts them as the deployment would.

Keys are age's X25519 keys. age 0.13 recommends its new post-quantum keys, but marlin-secrets
can't read those yet, so `marlin secrets` makes X25519 keys.

### Secret stores

marlin-secrets also reads HashiCorp Vault (or OpenBao), AWS Secrets Manager and Google Secret
Manager. Each store is off until its keys are set. Every store reads its secrets at startup and
again every `poll` (default `5m`; `0` reads only at startup and on reloads). A changed value goes
through a normal reload: it's checked with everything else, then applied, and components that
[rotate credentials](#rotating-credentials) start using it.

A field named like a key (`payments.api-key`) sets that key. Any other name is matched like an
environment variable, so `DB_PASSWORD` sets `db.password`. Values from stores rank like other
secrets: above the YAML files, below `.env`, the environment and flags.

```yaml
# Vault or OpenBao, KV version 2
marlin.secrets.vault:
  address: https://vault.internal:8200   # or VAULT_ADDR
  paths: [payments, shared]              # `vault kv get -mount=secret payments`; later paths win
  mount: secret
  kubernetes-role: payments              # log in as the pod's service account; else VAULT_TOKEN
  namespace: team-a                      # Vault Enterprise and HCP; or VAULT_NAMESPACE
  ca-file: /etc/ssl/vault-ca.pem         # when Vault's certificate has a private CA
```

```yaml
# AWS Secrets Manager
marlin.secrets.aws:
  secrets: [prod/payments, prod/webhook.secret]
  region: eu-west-1                      # or AWS_REGION
```

A secret that holds a JSON object, as the console's key/value view writes it, sets one key per
field. A plain secret sets the key named by the last part of its name, so `prod/webhook.secret`
sets `webhook.secret`. Credentials come from the standard AWS chain: `AWS_ACCESS_KEY_ID`, an EKS
service account's role, `~/.aws/credentials`, an ECS task role or the EC2 instance profile. The
role needs `secretsmanager:GetSecretValue` on each secret, and `kms:Decrypt` if the secret uses
its own KMS key. Each poll costs one API call per secret.

```yaml
# Google Secret Manager
marlin.secrets.gcp:
  project: my-project                    # or GOOGLE_CLOUD_PROJECT, or the credentials' project
  secrets: [payments, db-password, webhook-secret@3]   # latest version unless @version
```

Google secret names can't contain dots, so a plain secret is matched like an environment
variable: `db-password` sets `db.password`. JSON secrets set their fields. Credentials are
Application Default Credentials: `GOOGLE_APPLICATION_CREDENTIALS` (a service account key),
`gcloud auth application-default login` on a laptop, or the metadata server on GKE (Workload
Identity), Cloud Run and Compute Engine. The account needs `roles/secretmanager.secretAccessor`.

If a store can't be read at startup, the app doesn't start, and the message names the fix. If a
poll fails later, that reload is rejected, the current values stay, and the next poll tries
again.

## Rotating credentials

Change a password or key in the config files, a secret file or `secrets-<profile>.yml`, and the
next reload hands it to whatever uses it, without a restart:

| Keys | What happens |
| --- | --- |
| `db.user`, `db.password` (`Db.builder().fromConfig(config, "db")`) | New connections use them. Idle connections opened with the old ones close, and ones in use close when they're returned. |
| `auth.jwt-secret` or `auth.public-key` (`JwtAuthenticator`, marlin-accounts) | New access tokens are signed with the new secret. Tokens signed with the old one are accepted for `auth.rotation-overlap` (default `1h`, the longest access token marlin-accounts issues). |
| `marlin.mail.smtp.username`, `.password` | The next email signs in with them. |
| `marlin.storage.<name>.access-key`, `.secret-key`, `.session-token` | The next request and presigned URL are signed with them. Without keys in config, S3 uses the AWS chain, whose role credentials refresh on their own. |
| `marlin.redis.username`, `marlin.redis.password` | New connections sign in with them; open ones stay signed in. They take the place of the password in `marlin.redis.url`, which still needs a restart to change. |
| `marlin.kafka.properties.*`, such as `sasl.jaas.config` | Publishing moves to a new producer, and each consumer reconnects from its last committed offset. `marlin.kafka.bootstrap-servers` still needs a restart ([Kafka](../microservices/kafka.md#rotating-credentials)). |

Each one is **tried before anything changes**: the reload signs in to the database, the SMTP
server, Redis or Kafka with the new credentials, asks S3 for the bucket, or checks the new secret's
length. If that fails, the reload is rejected and the old credentials stay in use:

```text
Config reload (a change to config/application.yml) rejected; nothing changed and v4 stays in effect:
The new db.password didn't work: the database at jdbc:postgresql://db:5432/shop refused them (FATAL: password
authentication failed for user "shop"). Create the new user or password in the database first, then change db.user
and db.password
```

So rotate in this order: make the new credential valid at the provider (a second database
password or user, a second access key, `ACL SETUSER` with an added password), change the config,
check that the reload applied, then revoke the old one.

In your own code, a `Live<Secret>` component does the same: read it with `.get().reveal()` each
time. A library you build from config can register its own `ConfigChange` with
`config.watch(List.of("partner.api-key"), change)`; its `check` runs before the reload changes
anything, and `apply` after.

## Reading keys directly

Framework modules, and code that needs a key once, can read `Config` directly:

```java
@Provides
static PaymentsClient paymentsClient(Config config) {
    return new PaymentsClient(config.require("payments.url"), config.getDuration("payments.timeout", Duration.ofSeconds(5)));
}
```

`config.get(key, Type.class)` converts a value the way record components are converted, and
`config.require(key, Type.class)` fails, naming the key and its variable, when nothing sets it:

```java
Duration timeout = config.get("payments.timeout", Duration.class).orElse(Duration.ofSeconds(5));
int retries = config.require("payments.retries", int.class);
```

Prefer a record: direct reads aren't listed by `marlin config`, and their typos aren't caught.

## Testing

Tests run with the `test` profile, so `application-test.yml` holds settings for every test. Set
a value for one test class with `properties`, or for one test with the builder:

```java
@MarlinTest(value = AppModule.class, properties = "payments.currency=EUR")
class EuroPaymentsTest { }
```

```java
try (TestApp app = TestApp.builder(AppModule.class).property("payments.currency", "EUR").start()) {
    assertEquals(201, app.client().post("/payments", Map.of("name", "First")).status());
}
```

These have the highest precedence. Since tests start the app, a typo in `application.yml` or
`application-test.yml` fails them, as it would fail startup.

## Coming from NestJS

| NestJS | Marlin |
| --- | --- |
| `ConfigModule.forRoot({ isGlobal: true })` | Nothing to import: `Config` and records can be injected anywhere |
| `registerAs('payments', () => ({...}))` and `ConfigType<typeof payments>` | A [`@Config("payments")` record](#typed-config-records), checked at build time |
| `ConfigModule.forFeature(paymentsConfig)` | [`@Module(config = PaymentsConfig.class)`](#config-scoped-to-a-module) |
| `configService.get<number>('port')`, `getOrThrow` | `config.get("port", int.class)`, `config.require("port", int.class)` |
| `validationSchema` (Joi) or `validate` | Validation annotations on the record; every mistake is reported at startup, at once |
| `envFilePath: ['.env.local', '.env']` | [`marlin.config.env-files`](#env), where later files win |
| `ignoreEnvFile: true` | `env-files: []` |
| `load: [yamlConfig]` | `application.yml`, profile files and [`marlin.config.import`](#more-yaml-files) |
| `expandVariables: true` | `${VAR}` and `${VAR:default}` always work |
| `cache: true` | Records are read once; [`Live<T>`](#changing-values-while-the-app-runs) for values that change |

A factory that computes values, as `load: [() => ({...})]` does, is a record's compact constructor
or an `@Provides` method that builds something from a record.

## Coming from Spring Boot

| Spring Boot | Black Marlin |
| --- | --- |
| `@ConfigurationProperties("payments")` on a class or record | A [`@Config("payments")` record](#typed-config-records) |
| `@Value("${payments.url}")` | `config.require("payments.url", String.class)`; prefer a record |
| `application-{profile}.yml` | The same |
| `spring.profiles.active`, `SPRING_PROFILES_ACTIVE` | `--profile=prod`, `MARLIN_PROFILE` |
| Relaxed binding: `PAYMENTS_GATEWAYURL` | `PAYMENTS_GATEWAY_URL` for `payments.gateway-url` |
| `@RefreshScope` with Spring Cloud | [`Live<T>`](#changing-values-while-the-app-runs) |
| Spring Cloud Vault or Config Server | [Secret stores](#secret-stores) |

## When it fails

**A key the app reads directly is missing.** Startup stops with the key and its environment
variable:

```text
ConfigException: Missing required config key 'reports.api-key'. Set it in application.yml
  or as the environment variable REPORTS_API_KEY.
```

**A record's keys are missing, misspelt or can't be converted.** Every problem is listed at
once; see [Mistakes stop startup, all at once](#mistakes-stop-startup-all-at-once).

## Related pages

- [Providers](providers.md): config records are injected like providers
- [Modules](modules.md#module-scoped-configuration): scoping a record to a module
- [Health and shutdown](../fundamentals/health-and-shutdown.md): settings for draining and probes
- [Deployment](../deployment/overview.md): setting values for each environment
