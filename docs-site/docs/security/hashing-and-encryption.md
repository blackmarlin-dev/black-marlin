---
title: Hashing and encryption
---

# Hashing and encryption

`marlin-security` (`marlin add security`) has both, so an app that keeps its own secrets doesn't
need `marlin-accounts` for them.

**Hashing.** `PasswordHasher` writes Argon2id hashes in PHC format, at OWASP's minimum by
default (19 MiB, 2 iterations). Use it for anything you check but never read back: passwords,
PINs, recovery codes.

```java
PasswordHasher hasher = PasswordHasher.argon2id();
String stored = hasher.hash(pin);                    // $argon2id$v=19$m=19456,t=2,p=1$...
if (hasher.verify(attempt, stored) && hasher.needsRehash(stored)) {
    stored = hasher.hash(attempt);                   // made with older settings; store the new one
}
```

**Encrypting.** `Encryptor` is AES-256-GCM, for values you need back: API tokens of your users'
other accounts, documents, anything outside a database column. The second argument names what
the value is; a value only decrypts with the same name, so one copied into another field fails
instead of reading as the other's.

```java
@Provides
static Encryptor encryptor(Config config) {
    return Encryptor.require(config);                // fails at startup without keys, naming the fix
}
```

Then inject it where values are sealed and opened:

```java
@Injectable
public class GithubTokens {

    private final Encryptor encryptor;

    public GithubTokens(Encryptor encryptor) {
        this.encryptor = encryptor;
    }

    public String seal(String token) {
        return encryptor.encrypt(token, "integrations.github-token");
    }

    public String open(String sealed) {
        return encryptor.decrypt(sealed, "integrations.github-token");
    }
}
```

`index` gives a keyed hash, to find rows with an equal value without decrypting them:

```java
String lookup = encryptor.index(email, "invites.email");
```

The keys are the same ones [encrypted columns](../data/encrypted-columns.md) use, under
`marlin.encryption`:

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod
marlin secrets set marlin.encryption.index-key --generate --profile prod   # for index(...)
```

Each value records its key's id, so after you add `k2` and set `marlin.encryption.primary: k2`,
new values use `k2` and old ones still decrypt until you re-encrypt them and remove `k1`. The test
profile makes random keys when none are set. `marlin.data.encryption`, the settings' earlier
name, still works; `marlin doctor` suggests renaming it.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `Argon2PasswordEncoder`, `BCryptPasswordEncoder` | `argon2` or `bcrypt` from npm | `PasswordHasher.argon2id()` |
| `upgradeEncoding(...)` | Your own check | `needsRehash(stored)` |
| Spring Security Crypto's `Encryptors` | Node's `crypto` with AES-GCM by hand | `Encryptor`, with keys from config |

## Related pages

- [Encrypted columns](../data/encrypted-columns.md): `@Encrypt` on an entity's fields, with the same keys
- [Secrets](../overview/configuration.md#secrets): where the keys come from
- [Accounts and sessions](accounts.md): passwords hashed for you
