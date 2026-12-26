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
OneTimeCodes.Issued issued = codes.issue("verify-email", account.id());
mailer.send(Email.to(address).subject("Confirm your email").text("Your code is " + issued.code()));
...
if (!codes.verify("verify-email", account.id(), submitted)) {
    throw new HttpStatusException(400, "That code isn't right, or it expired.");
}
```

A code is 6 digits (`marlin.one-time-codes.length`), works once, lasts 10 minutes (`ttl`), and
allows 5 wrong tries (`max-attempts`). Issuing again replaces it, but not within 30 seconds
(`resend-after`), which answers 429. Only a salted hash is stored: `DatabaseOneTimeCodeStore`
shares codes between instances, `InMemoryOneTimeCodeStore` keeps them in one.
