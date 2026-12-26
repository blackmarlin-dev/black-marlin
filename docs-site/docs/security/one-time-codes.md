---
title: One-time passwords (OTP)
sidebar_label: OTP (one-time codes)
---

# One-time passwords (OTP)

`OneTimeCodes` (marlin-otp) is the same machinery for your own flows, such as confirming an
email address or a payment. `marlin add otp` (after `marlin add postgres`; accounts aren't needed)
writes `otp/OtpModule`, which provides `OneTimeCodes` on the database, and the
`marlin_one_time_codes` migration if it isn't there:

```bash
marlin add otp
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/java/com/example/shelf/otp/OtpModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Next: otp/OtpModule provides OneTimeCodes: issue a code for a purpose and a subject
  (codes.issue("verify-email", userId)), send it yourself (with marlin-mail, or your SMS
  provider's client), and check what the user types with codes.verify(...), which passes
  once. Codes are kept as salted hashes in marlin_one_time_codes; five wrong tries end a
  code.
```

Inject `OneTimeCodes` where you need it:

```java
@Injectable
public class EmailVerification {

    private final OneTimeCodes codes;
    private final Mailer mailer;

    public EmailVerification(OneTimeCodes codes, Mailer mailer) {
        this.codes = codes;
        this.mailer = mailer;
    }

    public void send(String accountId, String address) {
        OneTimeCodes.Issued issued = codes.issue("verify-email", accountId);
        mailer.send(Email.to(address)
            .subject("Confirm your email")
            .text("Your code is " + issued.code()));
    }

    public void confirm(String accountId, String submitted) {
        if (!codes.verify("verify-email", accountId, submitted)) {
            throw new HttpStatusException(400, "That code isn't right, or it expired.");
        }
    }
}
```

A code is 6 digits (`marlin.one-time-codes.length`), works once, lasts 10 minutes (`ttl`), and
allows 5 wrong tries (`max-attempts`). Issuing again replaces it, but not within 30 seconds
(`resend-after`), which answers 429. Only a salted hash is stored: `DatabaseOneTimeCodeStore`
shares codes between instances, `InMemoryOneTimeCodeStore` keeps them in one.

## Configuration

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.one-time-codes.length` | `6` | Digits in a code |
| `marlin.one-time-codes.ttl` | `10m` | How long a code works |
| `marlin.one-time-codes.max-attempts` | `5` | Wrong tries before the code stops working |
| `marlin.one-time-codes.resend-after` | `30s` | How soon a new code can replace it; sooner answers 429 |

## Testing

Ask for `OneTimeCodes` in a test, issue a code and check it:

```java
package com.example.shelf.otp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import dev.blackmarlin.otp.OneTimeCodes;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OneTimeCodesTest {

    @Test
    void aCodeWorksOnceForItsPurpose(OneTimeCodes codes) {
        var issued = codes.issue("verify-email", "account-1");
        assertFalse(codes.verify("confirm-payment", "account-1", issued.code()), "another purpose");
        assertTrue(codes.verify("verify-email", "account-1", issued.code()));
        assertFalse(codes.verify("verify-email", "account-1", issued.code()), "used up");
    }
}
```

To test a flow that sends the code, replace the mailer or SMS client with a fake that keeps
what it was asked to send, using `TestApp.builder(...).override(...)`.

## Coming from Spring Boot or NestJS

Spring Boot and NestJS leave this to you: a random code, a table or a cache entry with an
expiry, a hash, a counter for wrong tries and a limit on resends. `OneTimeCodes` is all of that,
shared by every instance through the database.

## Related pages

- [MFA](second-factors.md): sign-in codes by email and SMS use the same machinery
- [Mail](../techniques/mail.md): sending the code
- [Rate limits](../overview/interceptors.md#rate-limits): limiting the route that asks for codes
