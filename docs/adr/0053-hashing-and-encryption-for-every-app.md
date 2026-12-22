# 0053. Password hashing and encryption for every app, and encrypted MongoDB fields

**Status:** proposed · **Date:** 2026-12-22 · **Builds on:** [0025](0025-encrypted-columns-and-masked-values.md), [0026](0026-second-factors-and-one-time-codes.md), [0047](0047-mongodb-in-marlin-mongo.md)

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

## Not doing
- MongoDB's own field-level or Queryable Encryption: native libraries and paid editions. Apps
  that need it can configure the driver themselves.
- Encrypting whole documents or whole collections: encrypt the fields that hold secrets.
- Our own crypto primitives: AES-GCM from the JDK, Argon2id from Bouncy Castle.

## Consequences
- Any app gets a correct password hash and authenticated encryption with one dependency.
- Encrypted fields work the same on Postgres and MongoDB, with the same keys.
- marlin-security gains the Bouncy Castle dependency marlin-accounts had.
