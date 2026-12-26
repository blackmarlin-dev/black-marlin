---
title: One-time passwords (OTP)
sidebar_label: OTP (one-time codes)
---

# One-time passwords (OTP)

`OneTimeCodes` (marlin-otp) is the same machinery for your own flows, such as confirming an
email address or a payment. `marlin add otp` (after `marlin add postgres`; accounts aren't needed)
writes `otp/OtpModule`, which provides `OneTimeCodes` on the database, and the
`marlin_one_time_codes` migration if it isn't there. Inject `OneTimeCodes` where you need it:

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
