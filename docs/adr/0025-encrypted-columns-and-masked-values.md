# 0025. Encrypted columns and masked values

**Status:** accepted · **Date:** 2026-12-19

## Context
Apps keep values that a database dump, a backup or a read replica shouldn't reveal: national ids,
bank details, TOTP secrets (MFA comes next and needs this), API tokens of third parties. Disk and
TLS encryption don't help when someone runs `select` with a stolen login or reads a backup. Other
values are fine in the database but shouldn't reach every caller in full: a phone number in a
support tool, a card's last four digits.

What others do:
- JPA `AttributeConverter`s and Jasypt encrypt per column, but key rotation, search and the
  question "which key wrote this row?" are left to the app.
- Rails' Active Record Encryption has deterministic encryption for search, which leaks equal
  values across rows, and rotation with a list of previous keys.
- Postgres `pgcrypto` puts the key in SQL text, where it reaches logs and `pg_stat_statements`.

marlin-data generates readable mapping code at build time (ADR 0014), and config has secrets,
encrypted files and stores (ADR 0024). Both give a place to do this properly.

## Decision

### E1. `@Encrypt` on entity components
```java
@Table("customers")
public record Customer(@Id UUID id, String name,
                       @Encrypt(searchable = true) String taxId,
                       @Encrypt byte[] scan,
                       @Encrypt @Json BankAccount bank) {}
```
- **AES-256-GCM, in the app.** Each value gets a random 96-bit nonce. The column is `bytea`
  holding `version | key id | nonce | ciphertext and tag`. The associated data is
  `table.column`, so a value copied into another column or table fails to decrypt. Keys never
  appear in SQL. `null` stays `null`, so whether a value is present isn't hidden.
- **Types:** `String`, `byte[]` and `@Json` types; anything else fails the build and says to
  store it as a `String` or `@Json`.
- **Keys come from config**, which already keeps secrets in encrypted files or stores:
  ```yaml
  marlin.data.encryption:
    keys:
      k2: ${...}      # 32 random bytes, base64; set with `marlin secrets set ... --generate`
      k1: ${...}      # older keys stay until every row moved off them
    primary: k2       # new values use it
  ```
  Startup fails, naming the command that makes a key, when an entity has `@Encrypt` and no key is
  set. Tests get a random key when none is set; dev doesn't, because its database outlives a
  restart.
- **Rotation:** add a key and make it primary. Rows written from then on use it, and every key
  in the list still decrypts. `Encryption.reencrypt(db, Customer_.ENCRYPTED)` rewrites old rows in
  batches by id, so the old key can be removed. Keys are config, so the reload rules of ADR 0024
  apply: a new key is checked by encrypting and decrypting a value before it's used.
- **Where it happens.** Generated code wraps values in `Sql.encrypt(value, "customers.tax_id")`,
  and `Db` encrypts them as it binds them. Generated row mappers call
  `Columns.decrypt(row, column, "customers.tax_id")`, which reads the keys from the `Db` running
  the query (a `ScopedValue` while rows are mapped). So generated code holds no keys, there's no
  global key state, and two `Db`s in one JVM can use different keys.
- **Search is exact match, and only when asked for.** `@Encrypt(searchable = true)` adds a
  column, `<column>_index` by default, holding an HMAC-SHA256 of the value under
  `marlin.data.encryption.index-key`. `findByTaxId(String)` and `Customer_.taxId.eq(value)`
  compare that column. The index shows which rows share a value, so it's off by default.
  Changing the index key means rebuilding the index: `Encryption.reindex(...)`.
- **Encrypted components can't be compared, sorted or used in a range.** The build rejects
  `findByTaxIdStartingWith` and `findAllByOrderByTaxId`, naming why. Their `Customer_` properties
  are `EncryptedProperty`, offering only `isNull`, `isNotNull` and, when searchable, `eq`, so
  they can't be passed to keyset pagination. `Sort.by("taxId")` from a request fails at run
  time like any unknown sort field.
  Full `@Query` SQL is the app's own; the B2 check confirms the types match.
- **`marlin db sync` and the schema check** expect `bytea` for the column and its index.
  `marlin g migration` drafts both.

### E2. `@Mask` on values that leave the app
```java
public record CustomerView(UUID id, String name,
                           @Mask(keepLast = 4) String taxId,
                           @Mask(style = Mask.Style.EMAIL, unless = "customers.read-pii") String email) {}
```
- **Masked when written as JSON that leaves the app:** HTTP responses, and tool results an AI
  agent or MCP client reads (`Json.writeOutgoing`). Not when Marlin stores JSON it reads back
  (`@Json` columns, queue payloads, sessions, idempotency records), since masking there would
  lose the value. `@Mask` holds Jackson's serializer annotation, so DTOs, entities and nested
  records behave the same, and the processor needs no new code.
- **Styles:** `FULL` (`******`, the default), `keepFirst`/`keepLast` characters, `EMAIL`
  (`j******@example.com`) and `PHONE` (country code and the last two digits). Masks have a fixed
  length, so they don't reveal how long the value is.
- **`unless = "permission"`** shows the value to a caller who holds that permission (checked on
  the request's `Principal`). Outside a request, values stay masked.
- **Not `toString()`.** Records print their values, and Marlin doesn't rewrite them. A value
  that must never print or log anywhere is a `Secret` (ADR 0024), or keeps its own `toString`.
  Logs and audit details don't go through `@Mask`: log the id, not the record.

## As built
- **E1.** `@Encrypt` is in marlin-data, with `searchable` and `index` (the blind index column).
  Stored values are `1 | key id length | key id | 12-byte nonce | ciphertext and tag`, with
  `table.column` as associated data. `Db` binds `Sql.encrypt`/`Sql.index` values, which print
  as `EncryptedValue[customers.tax_id]` without the value. Generated readers call
  `Columns.decryptString`, `decrypt` or `decryptJson` while `Encryption.CURRENT` holds the keys
  of the `Db` running the query.
- Keys are read by `Db.fromConfig`. A generated repository whose entity has `@Encrypt`
  components fails at startup when there are none, naming `marlin secrets set
  marlin.data.encryption.keys.k1 --generate`, the CLI flag added for it. Searchable columns
  without `index-key` fail on first use, naming the same command for that key.
- The keys reload with config (`marlin.data.encryption.*`, now a watch pattern): the new keys
  are checked by encrypting and decrypting a probe, and a reload that removes every key is
  refused, keeping the old ones.
- `Customer_` gets `EncryptedProperty` fields and `ENCRYPTED`, the table's encrypted columns
  for `Encryption.reencrypt`, `reindex` and `encryptExisting`. Each works in batches of 500 by
  id. `reencrypt` and `reindex` update a row only if its stored value hasn't changed since it was
  read; `encryptExisting` only if the encrypted column is still null.
- The build rejects `@Encrypt` on ids, versions, timestamps, tenant, actor and deleted-at
  columns, on `@Query` result records, comparisons other than equality and null checks,
  equality without `searchable`, and `OrderBy` on an encrypted component.
- **E2.** `@Mask` is in marlin-core (`dev.blackmarlin.core.json`), since responses are written
  there. `Json.writeOutgoing` marks the JSON as leaving the app with a `ScopedValue`;
  `MaskSerializer` masks only then. Responses, `marlin-ai` tool results and the MCP server
  use it. `Json.write` is unchanged, so stored JSON keeps real values.

## Not doing
- **Deterministic encryption.** Blind indexes give the same equality search without making the
  ciphertexts equal.
- **Range or prefix search over encrypted values.** Every scheme for it leaks order or prefixes.
  Store a separate, coarser plain column when a query needs it, such as the year of a birth date.
- **A KMS envelope per row.** Keys come from config, which can come from Vault or a cloud secret
  manager (ADR 0024). Wrapping per-row keys with a KMS can come later behind the same format,
  which already has a version byte.

## Consequences
- An encrypted column costs about 30 bytes per value more than the plaintext. Encryption and
  decryption happen in the app, on rows actually read.
- Moving a column to `@Encrypt` needs a migration that rewrites existing rows.
  `Encryption.encryptExisting(...)` does it in batches when the old column is still `text`.
- MFA's TOTP secrets and the stored keys of third parties use `@Encrypt`.
