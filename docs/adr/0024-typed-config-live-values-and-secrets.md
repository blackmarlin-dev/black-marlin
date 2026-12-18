# 0024. Config: typed records, live values, and secrets that rotate

**Status:** accepted; C1–C5 built · **Date:** 2026-12-18

## Context
Config is read by key name at runtime (`config.getString("payments.url", ...)`). Nothing knows
which keys an app reads, a typo in `application-prod.yml` is silently ignored, changing a value
needs a restart, and secrets are hidden only when their key name looks secret. The vision
already promises typed config records validated with a message naming the key, and unknown keys
that fail early.

The user asked for config, env and secret changes in production that go further than Spring
Cloud Config, Vault and Jasypt. Each of those solves one piece:
- Spring Cloud Config needs a config server, and `@RefreshScope` silently ignores beans that
  don't refresh.
- Jasypt encrypts values but has no tooling for who may encrypt and who may decrypt.
- Vault stores secrets, but the app still has to notice a rotated password and use it.
- None of them says before a deploy that a secret is missing, or after a change that a value
  needs a restart to apply.

## Decision
Five steps, each committed on its own.

### C1. Typed config records
- **`@Config("payments")` on a record.** The processor generates `<Record>_Config`, which reads
  every component from config, converts it, validates it, and fails with one error listing every
  bad key. A record is injected wherever a constructor asks for it; no module lists it.
- **Keys are the component names in kebab case:** `gatewayUrl` is `payments.gateway-url`, set by
  `PAYMENTS_GATEWAY_URL` from the environment or `.env` even when no YAML file mentions it.
- **Types:** strings, numbers, booleans, enums, `Duration`, `URI`, `Path`, `LocalTime`,
  `ZoneId`, `Optional<T>`, `List<T>`, `Set<T>`, `Map<String, T>`, and nested records (their own
  prefix). Anything else fails the build and names the supported types.
- **Required unless stated otherwise.** A component without a value fails startup, unless it is
  `Optional`, a collection (empty), a nested record, or has `@Default("10s")`. Defaults are
  checked at build time with the same converter. The validation annotations used on request
  bodies (`@Min`, `@Pattern`, `@NotBlank`...) work here too.
- **Unknown keys under a record's prefix fail startup,** with the closest known key:
  `payments.gatway-url isn't a key of PaymentsConfig. Did you mean payments.gateway-url?`
  `@MarlinTest` starts the app, so a typo in `application.yml` or `application-test.yml` fails the
  tests. `marlin config check --profile prod` runs the same check for other profiles in CI, and
  `marlin build` runs it after compiling. The processor doesn't read YAML: it has no
  dependencies, and the files it would need aren't inputs of the compile task.
- **The build knows every key.** `marlin-metadata.json` lists each record's keys with type,
  default and whether they're required. `marlin config` shows them with their values and sources,
  and the Dev UI lists them.
- Framework modules keep reading their own `marlin.*` keys as before and can move to records
  later; unknown-key checks apply to record prefixes only.

### C2. Live values
- **`Live<T>` marks a component that changes while the app runs**: `Live<Integer> perMinute`.
  `get()` returns the current value and `onChange(listener)` reacts to a change. Every other
  component keeps its startup value.
- **Changes come from files and secret stores,** not environment variables, which can't change
  in a running process. Marlin watches `./config/` and mounted secret folders (Kubernetes
  updates mounted ConfigMaps and Secrets in place), and Redis `Broadcast` tells every instance to
  reload when one is asked to.
- **All or nothing.** A reload reads every source again and runs the same conversion, validation
  and unknown-key checks as startup. If any key fails, nothing changes and the error is logged.
  Otherwise every live value changes together, then listeners run.
- **Restart-only changes are reported, not ignored.** A changed key that no `Live` component
  reads logs `payments.gateway-url changed; PaymentsConfig reads it at startup, so restart to
  apply it`, and `/health` shows it.
- **Each change is versioned and audited**: the version, the changed key names and a short hash of
  each new value, never the value. The previous version can be restored.

### C3. Secrets
- **A `Secret` type** for components: its `toString`, JSON form, logs, the Dev UI and
  `marlin config` show `******`. `reveal()` returns the value. Any key read as a `Secret` is
  masked everywhere, whatever its name.
- **Secret sources** add keys below environment variables:
  - files in a folder, one key per file (Docker and Kubernetes secrets, `/run/secrets`);
  - values encrypted in the repository, below.
- **Encrypted values in git.** `config/secrets.<profile>.yml` holds keys in plain text and values
  encrypted with [age](https://age-encryption.org) for that profile's public keys.
  `marlin secrets set payments.api-key --profile prod` encrypts with the public keys only, so a
  developer can add a production secret without being able to read the others. The app decrypts
  with the private key from `MARLIN_SECRETS_KEY` or a mounted file. Java uses jagged, a
  maintained age implementation; the CLI uses the `age` crate. Diffs show which keys changed.

### C4. Rotation without downtime
Components that hold credentials declare how they take a new one:
- the database pool opens new connections with the new password and retires the old ones as they
  come back;
- the JWT checker accepts the previous key for an overlap period;
- SMTP, S3 and Redis clients use the new credentials on their next connection.

A `Secret` component can be `Live<Secret>` to get the same behaviour in app code.

### C5. External secret stores and checks before deploying
- Vault (KV v2, token or Kubernetes auth, lease renewal), AWS Secrets Manager and Google Secret
  Manager as sources, polled for changes, in a `marlin-secrets` module.
- `marlin config check --profile prod` confirms each required key is set somewhere: in files, as
  an encrypted value, or in the external store. With `--env-file` or in CI it also checks the
  deployment's environment. A missing secret fails the pipeline, not the app at 3 a.m.

## As built (C1)
- Generated wiring asks `ConfigRecords.bind(c, PaymentsConfig.class, PaymentsConfig_Config.READER)`,
  which reads the record the first time through the new `Container.shared` (a test's override
  wins) and keeps a list of the records read, for the Dev UI and the reloads of C2.
- `Config.lookup(key)` falls back to the environment variable and `.env` entry named after the
  key; `Config.get` is unchanged, so framework keys keep their behaviour.
- Readers collect problems in `ConfigRead` and throw one `ConfigException` from `finish`. A key
  already reported as missing or invalid doesn't also get its constraint's message.
- The CLI's checks (`marlin config check`, and the one `marlin build` runs on every profile file)
  reuse the metadata's key list and match keys the way the runtime does. They convert numbers,
  booleans, durations and enums; other types are left to startup.

## As built (C2)
- `Live<T>` holds a value, list, set or map. `Live<SomeRecord>` fails the build: the nested
  record's own components say which of them can change.
- Each generated reader also has `update(current, fresh, changes)`, which queues the fresh value of
  every `Live` component (nested records included) into a `LiveChanges`. Only values that differ
  are queued. `ConfigReloader` reads every bound record first and applies the queued values only
  when all of them read cleanly; listeners run after every value is set, and a failing listener
  is logged without undoing the change.
- `ConfigReloader` is registered by `MarlinApp`. It's a `Lifecycle` (the file watcher, batching
  changes for `marlin.config.reload.settle`, off with `marlin.config.reload.watch: false`), a
  `HealthCheck` named `config` (version and `restartRequired`), and a `Broadcast` subscriber on
  `marlin.config.reload`.
- Restart-required keys are reported against startup, not the previous version, so a key changed
  and changed back stops being reported. A list item is reported under its list key.
- The reloader keeps the last 20 changes; `rollback()` applies the version before the last
  applied change through the same path as a reload.
- The Dev UI's **Typed config** section shows the version, the restart-required keys and a
  **Reload config** button (`POST /_marlin/api/config/reload`, which requires the `X-Marlin-Dev`
  header). `marlin config` marks live keys, from the metadata's `live` field.

## As built (C3)
- `Secret` (core) prints and serializes as `******`, compares in constant time, and has one hash
  code for every value. Records register their `Secret` keys when read, so `Config.isSecretKey`,
  `describe()`, the Dev UI and `marlin config` (from the metadata's new `secret` field) mask them.
  `@Default` on a `Secret` fails the build.
- Config errors no longer echo a rejected value when the key is secret, by type or by name (a
  `@Min` on `token-length` used to print it).
- Secret sources sit between the YAML files and `.env`. Core reads secret files
  (`marlin.secrets.dirs`, else `/run/secrets` when it exists; a name with a dot is a key, any other
  is matched like an environment variable) and loads `SecretSource` implementations through
  `ServiceLoader`, so jagged stays out of core. Keys a source sets are masked and skip placeholder
  resolution. The reloader watches the secret folders too.
- The encrypted file is `secrets-<profile>.yml` next to `application-<profile>.yml`, on the
  classpath (or in `./config`), not `config/secrets.<profile>.yml`: `./config` isn't in the image
  `marlin add docker` builds, and an encrypted file is safe to package. Core fails startup, naming
  `marlin add secrets`, when the file exists and no source is installed.
- Keys are classic X25519 age keys. age 0.13 deprecates them in favour of post-quantum hybrid keys,
  which jagged 1.0.0 can't decrypt; the CLI enables the crate's `legacy` feature. Moving to
  post-quantum keys waits for a Java implementation, and the file format won't change: recipients
  can be mixed.
- The private key comes from `MARLIN_SECRETS_KEY`, `marlin.secrets.key-file`, or
  `.marlin/keys/<profile>.key`, which `marlin secrets init` writes (mode 600) and `.gitignore`
  excludes, as new projects' `.gitignore` does too.
- `marlin secrets set` reads the value from a hidden prompt, stdin or `--from-file`, never an
  argument, which shell history would keep. `add-recipient` decrypts with this machine's key and
  encrypts every value again. There's no `remove-recipient`: revoking means changing the secrets.
- Reload audits record `secret` instead of a hash for secret keys: a short hash of a short secret
  can be checked against guesses.

## As built (C4)
- Core's `Config.watch(keys, ConfigChange)` is how a component takes new values for keys it read
  at startup. Every version of a config shares the watchers, so modules register on the `Config`
  their builders already get. A reload runs every affected watcher's `check(fresh)` after the
  records read cleanly and before anything changes; one failure rejects the reload, with the
  watcher's message. Then `Live` values change, then each `apply(fresh)` runs. Watched keys
  count as live, not restart-required.
- `Db` signs in once with new `user`/`password` in `check`. After the swap, connections carry a
  generation number: idle ones from before close at once, and ones in use close when returned.
- `JwtAuthenticator` (built from config with a secret or public key) keeps the previous key for
  `auth.rotation-overlap`, default an hour, which covers marlin-accounts' longest access token.
  `Accounts` signs with the new secret at once. Keys from an issuer or JWKS already rotate
  through the provider.
- `SmtpTransport` signs in to the server in `check` and swaps its settings and session together.
  `S3Storage` sends a signed `HEAD` for the bucket and treats 401 or 403 as a refusal. It only
  watches keys set in config, because `AWS_*` variables can't change in a running process.
- `Redis` gained `marlin.redis.username` and `.password`, which take the place of the URL's. New
  connections get credentials from a supplier (Jedis `credentialsProvider`); `check` opens one
  connection and sends `PING`. A changed URL still needs a restart, since it may name another
  server. A Redis that starts without a password can't gain one without a restart.
- `Live<Secret>` needed nothing new: C2's `Live` and C3's `Secret` compose.

## As built (C5)
- `SecretSource` gained `poll(context)`: a store returns how often to read it again.
  `ConfigReloader` starts one virtual thread at the shortest interval, and each poll is an
  ordinary reload: checked as a whole, then applied, with the same history, audit and rollback.
  `Sink.putVariable` lets a store set values named like environment variables (`DB_PASSWORD`), as
  secret files already could.
- marlin-secrets has three more sources. Each is off until its `marlin.secrets.<store>.*` keys
  are set. A field named like a key sets that key; any other name is matched like an environment
  variable. The default poll is 5 minutes, and `poll: 0` turns it off.
  - **Vault or OpenBao**: KV v2 at `marlin.secrets.vault.address`/`.paths`/`.mount`. It logs in with
    `VAULT_TOKEN`, or with Kubernetes auth from the pod's service account token. A Kubernetes login
    is kept until two thirds of its lease has passed, then repeated. Static tokens aren't renewed;
    a periodic token kept alive by Vault Agent covers that case. It supports namespaces and a
    private CA file.
  - **AWS Secrets Manager**: `marlin.secrets.aws.secrets`. A JSON secret sets its fields; a plain
    one sets the key named by the last part of its name.
  - **Google Secret Manager**: `marlin.secrets.gcp.secrets`, at the latest version or `name@version`.
    Credentials are Application Default Credentials: a service account key (an RS256 JWT
    exchanged for a token), gcloud's application-default login, or the metadata server (GKE
    Workload Identity, Cloud Run, GCE). Payload checksums are verified.
- A new module, marlin-aws, holds SigV4 (moved from marlin-storage) and the standard credentials
  chain: the `AWS_*` variables, web identity (EKS IRSA, through STS), `~/.aws/credentials`, the
  container endpoint (ECS, EKS Pod Identity), then IMDSv2. Temporary credentials refresh five
  minutes before they expire. If a refresh fails, the current credentials are used until they
  expire. S3 storage uses the chain when its keys aren't in config, so it now runs on instance
  and pod roles.
- **Check before deploying.** `--marlin.config.check=true` (or `MARLIN_CONFIG_CHECK=true`) starts
  the app as far as installing features. Config loads with every store, the modules are wired so
  their records are read, and then the app exits: 0 with a report of the records read and where
  the secrets came from, never their values; 1 with the message that would have stopped
  startup. It skips startup tasks such as migrations, `onStart` and the port. `marlin config
  check --strict` builds the app and runs this. `--env-file` supplies the deployment's
  variables to both the file checks and the app. The file-only required-key check that
  `--strict` used to do is gone: it couldn't see what a store would provide, and the started
  app can.

## Not doing
- **A config server.** Files, mounted secrets, Redis broadcast and the secret stores already
  deliver changes, and a server would be one more thing to run and secure.
- **Refreshing arbitrary beans.** Only `Live` components change. Anything else reports that it
  needs a restart, instead of half-applying a change.

## Consequences
- Apps get typed, documented config at no runtime cost: the readers are generated, readable code.
- Unknown keys fail tests and CI, not only the processor, because the processor doesn't read YAML.
- `Live` values must be read with `get()` each time, which the type makes visible.
