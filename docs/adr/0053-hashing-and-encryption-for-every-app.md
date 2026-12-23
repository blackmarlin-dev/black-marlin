# 0053. Password hashing and encryption for every app, and encrypted MongoDB fields

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0025](0025-encrypted-columns-and-masked-values.md), [0026](0026-second-factors-and-one-time-codes.md), [0047](0047-mongodb-in-marlin-mongo.md)

## Context
NestJS's "Encryption and hashing" page points at Node's `crypto` for AES and at bcrypt or argon2
for passwords, and leaves the rest to the developer. Marlin goes further, but only inside two
modules:
- **Hashing:** marlin-accounts' `PasswordHasher` writes Argon2id hashes in PHC format with
  OWASP's minimum settings, verifies older settings and says when to rehash. An app that keeps
  its own users, or hashes something else secret (recovery codes, PINs), has to add
  marlin-accounts, with its tables and routes, to get it.
- **Encryption:** marlin-data's `@Encrypt` columns are AES-256-GCM with a random nonce, the
  column as associated data, key ids for rotation, `reencrypt`, and a keyed hash for exact-match
  search. The keys live in `marlin.data.encryption`, and the code is tied to `Db`.
- **MongoDB documents can't be encrypted** at all. MongoDB's own client-side field-level and
  Queryable Encryption need a native library (`crypt_shared` or `mongocryptd`), and Queryable
  Encryption needs Atlas or Enterprise.

## Decision

### Hashing and encryption in marlin-security
- `PasswordHasher` moves to marlin-security (`dev.blackmarlin.security.PasswordHasher`), with its
  Bouncy Castle dependency. marlin-accounts uses it from there. 0.1.0 isn't on Maven Central yet,
  so the move needs no deprecated copy.
- A new `Encryptor` in marlin-security holds the keys and does what marlin-data's `Encryption`
  does today, for any bytes or string, with associated data the caller names:

  ```java
  String sealed = encryptor.encrypt("4111 1111 1111 1111", "payments.card");
  String card = encryptor.decrypt(sealed, "payments.card");
  String lookup = encryptor.index("4111 1111 1111 1111", "payments.card"); // keyed hash, for exact matches
  ```

  Same format (version, key id, nonce, ciphertext and tag), same rotation: add a key, make it
  primary, re-encrypt, remove the old one.
- Keys come from `marlin.encryption` (`keys`, `primary`, `index-key`). `marlin.data.encryption`
  keeps working as the same settings under the old name, and `marlin doctor` suggests the new one.
- marlin-data's `Encryption` becomes a thin layer over `Encryptor` (columns as associated data,
  rows on this thread), so values written before the change still decrypt. The test suite
  proves it with values written by the current code.

### `@Encrypt` on MongoDB documents
- `@Encrypt` (and `@Encrypt(searchable = true)`) on a `@Document` record's `String` or `byte[]`
  component. The generated codec encrypts in `toDocument` and decrypts in `fromDocument` through
  the `Encryptor` that `Mongo` is built with (as `Db` holds the keys for columns), so generated
  code never holds a key. `collection.field` is the associated data, and the stored value is a
  string in the shared format. An app with encrypted fields and no keys fails at startup, naming
  `marlin.encryption.keys`.
- A searchable field also stores its keyed hash in `<field>_idx`. Derived finders and typed
  filters on the field (`findByTaxId`, `eq`) compare hashes; other operators on it (`$gt`,
  regex, sort) fail the build, naming why.
- The validator expects strings for encrypted fields; an index declared on one is put on the hash.
- The Dev UI's Documents section marks encrypted fields, and the document browser shows their
  stored form, never the plain value.
- `marlin g mongo-migration --encrypt orders.taxId` writes a migration that encrypts existing
  values in batches, the way marlin-data's guide does it for columns.

## Phases
1. `PasswordHasher` and `Encryptor` in marlin-security, `marlin.encryption`, marlin-data on top,
   the compatibility tests.
2. `@Encrypt` on MongoDB documents, searchable fields, the migration generator, the Dev UI.

### Phase 1 as built (2026-12-23)
- `dev.blackmarlin.security.PasswordHasher` and its test moved unchanged; Bouncy Castle is now
  marlin-security's dependency, not marlin-accounts'.
- `Encryptor`: `of`, `random`, `generate`, `fromConfig` (empty without keys, random keys in the
  test profile), `require` (fails naming `marlin secrets set marlin.encryption.keys.k1
  --generate`), `encrypt`/`decrypt`/`index` for `byte[]` and for `String` (base64 of the same
  format), `keyOf`, `isEncrypted`, `primary`, `keyIds`, `indexes`. Failures are an
  `EncryptionException` whose message names the fix; a missing `index-key` is a
  `ConfigException`.
- `marlin.encryption` is read first; `marlin.data.encryption` when it sets no keys. Both setting
  keys fails at startup, saying to keep one. Messages name whichever the keys came from, so an app
  on the old name sees the old name. `Encryptor.WATCHED` lists both patterns, and `Db` reloads
  keys on either.
- marlin-data's `Encryption` wraps an `Encryptor` (`Encryption.with(encryptor)`,
  `encryption.encryptor()`) and keeps its API and its column-specific messages. marlin-data now
  depends on marlin-security, so apps with marlin-data carry Bouncy Castle (about 8 MB).
- The compatibility test decrypts a value and checks a lookup hash written by the old
  `Encryption`, in both marlin-security and marlin-data.
- `marlin doctor` warns when an `application*.yml` or `secrets-*.yml` still sets
  `marlin.data.encryption.*`. The CLI, the accounts template, the e2e script and the guides use
  `marlin.encryption`.

### Phase 2 as built (2026-12-23)
- `dev.blackmarlin.mongo.Encrypt(searchable)` on a `@Document` record's `String` or `byte[]`
  component. marlin-mongo depends on marlin-security. `Mongo.builder().fromConfig` reads
  `marlin.encryption` (random keys in the test profile); `Builder.encryptor(...)` and
  `Mongo.of(client, database, encryptor)` take keys in code.
- **How the keys reach the codec:** generated codecs stay singletons and call `MongoEncryption`
  (`encrypt`, `index`, `decryptString`, `decryptBytes`). `Mongo.withKeys` binds the keys in a
  `ScopedValue` where codecs run: the repository's writes and reads, `@OnChange` listeners and the
  migration runner. It's public for batch jobs. Outside those, such as in a typed driver
  collection, reading an encrypted field fails, saying to use the repository.
- A repository whose document has encrypted fields refuses to start without keys, naming
  `marlin secrets set marlin.encryption.keys.k1 --generate`.
- Searchable fields store the hash in `<field>_idx`. Derived `findByX` and `findByXIn`, and the
  generated `SearchableProperty`'s `eq` and `in`, build a filter that hashes when the repository
  runs it (`MongoEncryption.matches`), so the keys are bound by then. A non-searchable field's
  `EncryptedProperty` has only null checks, so comparing it doesn't compile. Other finder suffixes,
  `@Query`/`@Aggregate` templates naming the field, an index on a non-searchable field, a stored
  name colliding with `<field>_idx`, and `@Encrypt` on an `@Id`, `@Ref`, system field, embedded
  record or other type fail the build. Sorting by an encrypted field (`PageRequest`) answers 400.
- The validator expects strings for the field and its hash; an `@Index`/`@Unique` goes on the
  hash, and a duplicate's 409 names the component.
- `MongoEncryption.encryptExisting(collection, field, searchable)` encrypts plain values in
  batches of 500 and skips values that decrypt, so it can run again. `reencrypt` and `reindex`
  (beyond the decision) do rotation the way marlin-data's do. `marlin g mongo-migration <name>
  --encrypt collection.field` finds the record and component in the sources, checks it has
  `@Encrypt`, and writes the migration with the right `searchable`.
- The Dev UI marks `@Encrypt` and `@Encrypt(searchable, hash in <field>_idx)` fields and notes
  that the browser shows ciphertext, which it does because it reads raw documents.
- Fixed on the way: `In` finders refused `List<String>` parameters, because the check compared
  them with the generic `List<E>`.
- Not built: live key reload for MongoDB. `Db` swaps keys on a config reload; `Mongo` reads them
  at startup, so rotating keys for documents needs a restart.

## Not doing
- MongoDB's own field-level or Queryable Encryption: native libraries and paid editions. Apps
  that need it can configure the driver themselves.
- Encrypting whole documents or whole collections: encrypt the fields that hold secrets.
- Our own crypto primitives: AES-GCM from the JDK, Argon2id from Bouncy Castle.

## Consequences
- Any app gets a correct password hash and authenticated encryption with one dependency.
- Encrypted fields work the same on Postgres and MongoDB, with the same keys.
- marlin-security gains the Bouncy Castle dependency marlin-accounts had.
