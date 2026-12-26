---
title: Encrypted columns
---

# Encrypted columns

`@Encrypt` keeps a column's values encrypted in the database, so a stolen login, a copied table
or a backup shows only ciphertext. The app encrypts before writing and decrypts while reading:

```java
@Table("customers")
public record Customer(@Id UUID id, String name,
                       @Encrypt(searchable = true) String taxId,
                       @Encrypt byte[] scan,
                       @Encrypt @Json BankDetails bank) {
}
```

- `String`, `byte[]` and `@Json` components can be encrypted. The column is `bytea`, which the
  [schema check](schema-checks.md) expects and `marlin g migration`
  drafts.
- Values are AES-256-GCM, bound to their table and column: a value copied into another column
  doesn't decrypt, and a changed byte fails the read and names the column.
- `@Id`, `@Version`, timestamps, `@TenantId`, `@CreatedBy`/`@UpdatedBy` and `@DeletedAt` can't
  be encrypted.

## Keys

Keys come from config, so they can live in a [secret store or encrypted secrets](../overview/configuration.md#secrets):

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod
# for searchable columns
marlin secrets set marlin.encryption.index-key --generate --profile prod
```

`--generate` writes 32 random bytes in base64 without showing them. Each key has an id (`k1`
here), which is stored with every value, so old values still decrypt after a new key is added.
With more than one key, `marlin.encryption.primary` names the one new values use. The test
profile makes random keys when none are set; other profiles without keys fail at startup, naming
the command above.
The same keys encrypt values outside columns through [`Encryptor`](../security/hashing-and-encryption.md).
`marlin.data.encryption`, the settings' earlier name, still works; `marlin doctor` suggests
renaming it.

## Searching

Encrypted values can't be compared, sorted or matched by prefix: the build rejects
`findByTaxIdStartingWith` or `OrderByTaxId`, and `Customer_.taxId` offers only `isNull`,
`isNotNull` and `eq`. `eq` and `findByTaxId(String)` need `@Encrypt(searchable = true)`, which
adds a `bytea` column, `tax_id_index` by default (`@Encrypt(index = "...")` names another),
holding an HMAC-SHA256 of the value under `index-key`. The index shows which rows share a value,
so add it only for columns you look up.

## Rotating keys

1. Add the new key next to the old one and make it primary:
   `marlin.encryption.keys.k2` and `marlin.encryption.primary: k2`. With a
   [secret store](../overview/configuration.md#secret-stores) polling, the running app picks it up without a
   restart; it checks the new keys first and keeps the old ones if they don't work.
2. Move old values to the new key, from a job or a one-off command:
   `Encryption.reencrypt(db, Customer_.ENCRYPTED)`. It works in batches by id and returns how many
   values it rewrote; run it until it returns 0.
3. Remove `k1`. A value still under a removed key fails to read and says which key to add back.

A new `index-key` needs `Encryption.reindex(db, Customer_.ENCRYPTED)`; searches miss rows until it
finishes.

## Encrypting an existing column

Add the `bytea` column next to the plain one, encrypt the existing rows, then drop the plain
column in a later migration:

```java
Encryption.encryptExisting(db, Customer_.ENCRYPTED, "tax_id_plain", "tax_id");
```

It encrypts rows whose encrypted column is still null, and fills the blind index too.

## Testing

The test profile makes keys when none are set, so tests read and write encrypted columns
without setup. To check that the table holds no plain text, read the column with `Db`:

```java
package com.example.shelf.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.example.shelf.AppModule;
import com.example.shelf.orders.entity.Customer;
import com.example.shelf.orders.repository.CustomersRepository;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class EncryptedTest {

    @Test
    void theTableHoldsCiphertextAndLookupsWork(CustomersRepository customers, Db db) {
        Customer ada = customers.insert(new Customer(null, "Ada", "GB-1820"));

        assertEquals(ada, customers.findByTaxId("GB-1820").orElseThrow());
        byte[] stored = db.query("select tax_id from customers where id = ?",
            row -> row.getBytes(1), ada.id()).getFirst();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("GB-1820"));
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| A JPA `AttributeConverter` that encrypts | A TypeORM column `transformer`, or a Prisma encryption extension | `@Encrypt` |
| A hash column of your own for lookups | The same, by hand | `@Encrypt(searchable = true)`, a blind index |
| Re-encrypting with a script | The same | `Encryption.reencrypt` and `Encryption.reindex` |

## When it fails

**A text column**: encrypted values need `bytea`:

```text
Bookmark.java:23: error: Bookmark.note is stored encrypted, as bytea, but bookmarks.note
  is text. Change the column to bytea in a new migration (`marlin g migration` drafts it),
  or remove @Encrypt.
```

**A comparison encrypted values can't make**:

```text
CustomersRepository.java:15: error: findByTaxIdStartingWith compares taxId, which is
  @Encrypt. Encrypted values can only be matched exactly (with @Encrypt(searchable =
  true)) or checked for null. Keep a separate plain column for other searches.
```

**No keys** outside the test profile stops the app at startup:

```text
ConfigException: Customer has @Encrypt components, but marlin.encryption has no keys. Make
  one with `marlin secrets set marlin.encryption.keys.k1 --generate --profile <profile>`,
  or set marlin.encryption.keys.k1 to 32 random bytes in base64 from your secret store.
```

## Related pages

- [Hashing and encryption](../security/hashing-and-encryption.md): `Encryptor`, for values outside columns
- [Configuration](../overview/configuration.md#secrets): where the keys live
- [Masking](../security/masking.md): hiding values in responses
