---
title: Mail
---

# Mail

marlin-mail sends emails: welcome messages, receipts, password resets, sign-in codes. You write an
`Email`, and `Mailer` renders it and sends it, now or through the queue.

```java
@Injectable
public class WelcomeEmails {

    private final Mailer mailer;

    public WelcomeEmails(Mailer mailer) {
        this.mailer = mailer;
    }

    public void send(User user, String link) {
        mailer.queue(Email.to(user.email())
            .subject("Welcome to Acme")
            .template("emails/welcome", Map.of("name", user.name(), "verifyUrl", link)));
    }
}
```

- **Templates.** HTML bodies come from the app's [templates](templates.md), jte or Handlebars.
  The plain-text version is made from the HTML.
- **The queue.** `mailer.queue(...)` sends from the [queue](queues.md): after the transaction
  commits, with retries when the mail server is down.
- **SMTP.** Emails go to your provider's SMTP server. Amazon SES, SendGrid, Postmark, Resend,
  Mailgun and Google Workspace all accept SMTP.
- **Development and tests.** Without an SMTP server, emails are kept in memory. The
  [Dev UI](../fundamentals/dev-mode.md) shows them with a preview, and tests read them back.

## Adding mail

```bash
marlin add mail
```

This writes `mail/MailModule`, adds the SMTP settings to `application.yml` and `.env.example`,
and keeps emails in memory in tests. When the app already has templates and a queue
(`marlin add template`, `marlin add queue`), the module uses them and a welcome email is written
to `src/main/jte/emails/welcome.jte` (or `templates/emails/welcome.hbs`):

```java
@Module(imports = {TemplateModule.class, QueueModule.class}, exports = Mailer.class)
public final class MailModule {

    @Provides
    static Mailer mailer(Config config, Templates templates, Queues queues) {
        return Mailer.builder().fromConfig(config).templates(templates).queues(queues).build();
    }
}
```

Without them, the module builds the `Mailer` from config alone. To add them later, run
`marlin add template` or `marlin add queue`, delete `MailModule.java`, and run `marlin add mail`
again. Import `MailModule` in the modules that send email.

## Writing an email

```java
Email.to("Ada Lovelace <ada@example.com>")
    .cc("billing@example.com")
    .bcc("audit@acme.com")
    .replyTo("support@acme.com")
    .subject("Invoice 1042")
    .template("emails/invoice", Map.of("invoice", invoice))
    .attach("invoice-1042.pdf", pdf, "application/pdf")
    .header("List-Unsubscribe", "<https://acme.com/unsubscribe?u=42>");
```

| Method | What it sets |
| --- | --- |
| `Email.to(...)`, `addTo`, `cc`, `bcc` | Recipients, as `ada@example.com` or `Ada Lovelace <ada@example.com>`. Bcc recipients aren't in the headers. |
| `from(...)` | The sender. Without it, `marlin.mail.from`. |
| `replyTo(...)` | Where replies go. |
| `subject(...)` | The subject. It's required, and it's one line. |
| `html(...)`, `text(...)` | The bodies. With only HTML, the text version is made from it. |
| `template(name, model)`, `with(key, value)` | The HTML body from a template. |
| `attach(name, bytes, type)`, `attach(path)` | An attached file. |
| `inline(id, name, bytes, type)` | An image the HTML shows with `<img src="cid:id">`. |
| `header(name, value)` | Another header, such as `List-Unsubscribe`. |

Addresses, subjects and headers containing line breaks are refused, so a value from a form can't
add a recipient or a header.

### The text version

Mail clients that don't show HTML, and spam filters, read the text version. Made from the HTML,
it keeps:
- paragraphs and line breaks;
- list items, as `- item`;
- links, as `Verify your email (https://...)`;
- images, as their alt text.

It leaves out the head, styles and scripts. To write the text yourself, call `.text(...)` as
well as `.html(...)` or `.template(...)`.

### Templates for email

Email clients ignore most CSS in `<style>` blocks, so style emails with inline `style`
attributes, as the generated `emails/welcome` does. A layout shared by your emails is a template
like any other: `@template.emails.layout(...)` in jte, or a partial in Handlebars.

## Sending now or later

| | `mailer.send(email)` | `mailer.queue(email)` |
| --- | --- | --- |
| Renders the email | now | now, so a template mistake fails here |
| Talks to the mail server | now, and waits | from a worker |
| In a transaction | sends even if it rolls back | sends only if it commits |
| When the server is down | throws `MailException` | retries: 5 attempts, 30 s apart and doubling |
| Returns | the Message-ID | the job's id |

Queue emails that follow a change in the database, such as a signup or an order. Send now when
the caller needs to know at once, such as a "send me a test email" button.

```java
@Transactional
public Account signUp(Signup signup) {
    Account account = accounts.insert(...);
    mailer.queue(Email.to(account.email()).subject("Welcome to Acme")
        .template("emails/welcome", Map.of("name", account.name(), "verifyUrl", verifyLink(account))));
    return account;
}
```

The queued job holds the finished email, so a template edited later doesn't change emails
already queued. Attachments are stored in the job too: queued emails over
`marlin.mail.max-queued-size` (10MB) are refused, so link to large files with
[`storage.url(key, ttl)`](files.md#storage) instead.

Job options go in the second argument:

```java
mailer.queue(email, job -> job.id("welcome:" + account.id()).delay(Duration.ofMinutes(10)));
```

An `id` keeps the same email from being queued twice while its job exists.

### Failures

- **A refusal is permanent.** When the server answers 5xx (no such mailbox, sender not allowed),
  sending again won't help. A queued email fails at once and stays in the failed list.
- **Everything else is retried.** That includes timeouts, refused connections, 4xx answers and a
  wrong password, which you can fix and redeploy.

`MailException.permanent()` tells the two apart when you call `send`.

Failed emails are in the Dev UI's Queues section, in the `mail` queue, where they can be retried
or removed. Change the queue's settings under `marlin.queues.mail`, such as `attempts` or
`concurrency` (2).

## SMTP

```yaml
marlin:
  mail:
    from: ${MAIL_FROM:hello@example.com}
    smtp:
      host: ${SMTP_HOST:}
      port: ${SMTP_PORT:587}
      username: ${SMTP_USERNAME:}
      password: ${SMTP_PASSWORD:}
      security: ${SMTP_SECURITY:starttls}
```

| `security` | Port | |
| --- | --- | --- |
| `starttls` (default) | 587 | The connection is upgraded to TLS, which the server must offer |
| `tls` | 465 | TLS from the start |
| `none` | 25, or 1025 for Mailpit | No encryption: only for a server on your machine or network |

The server's certificate is checked against its host name. Each email opens its own connection.

Your provider's dashboard gives the host, the username and the password (often an API key). Most
providers also require the `from` address or its domain to be verified first.

### Where emails go

`marlin.mail.transport` picks where emails go:

| `transport` | Emails |
| --- | --- |
| `smtp` | go to `marlin.mail.smtp.host` |
| `memory` | are kept: the Dev UI shows them and tests read them |
| unset | `smtp` when `smtp.host` is set; otherwise `memory` in the dev and test profiles. Other profiles fail to start, so production never drops emails silently. |

`marlin.mail.redirect-to: qa@acme.com` sends every email to that inbox instead, with the real
recipients in an `X-Marlin-Original-To` header. It's for staging. The app warns when it's set in
the prod profile.

### Other providers

A `MailTransport` sends rendered emails. To use a provider's HTTP API instead of SMTP, implement
it and pass it to the builder:

```java
return Mailer.builder().fromConfig(config).templates(templates).queues(queues)
    .transport(new PostmarkTransport(config)).build();
```

Throw `MailException` with `permanent = true` when retrying can't help.

## In the Dev UI

In the dev profile, without `SMTP_HOST`, emails are kept and listed in the Dev UI at
`/_marlin#mail`, newest first. For each email you can:
- preview its HTML, at desktop or phone width;
- read its text version and headers;
- download its files;
- click its links, such as a verification link, without leaving the Dev UI.

The preview runs no scripts. **Clear** forgets the kept emails.

To see emails in a real mail client instead, run [Mailpit](https://mailpit.axllent.org/) and point
the app at it:

```bash
docker run -d -p 1025:1025 -p 8025:8025 axllent/mailpit
# .env
SMTP_HOST=localhost
SMTP_PORT=1025
SMTP_SECURITY=none
```

## Tests

`marlin add mail` sets `marlin.mail.transport: memory` in `application-test.yml`. Tests read the
emails with `mailer.memory()`:

```java
@MarlinTest(AppModule.class)
class SignupsControllerTest {

    @Test
    void aSignupQueuesAWelcomeEmail(TestClient client, Mailer mailer) {
        client.post("/signups", new Signup("Ada", "ada@example.com"));

        MailMessage mail = mailer.memory().await("ada@example.com", Duration.ofSeconds(10));
        assertEquals("Welcome to Acme", mail.subject());
        assertTrue(mail.text().contains("Verify your email"));
        client.get(URI.create(mail.links().getFirst()).getPath());
    }
}
```

- `await(...)` waits for a queued email. It names the emails that did arrive when none matches.
- `last()` and `to(email)` read the emails already kept, and `clear()` forgets them.
- `mail.links()` and `mail.link("verify")` read the HTML's links, for following a verification
  or reset link.
- `mailer.render(email)` builds an email without sending it, for testing a template.

## Settings

| Key | Default | |
| --- | --- | --- |
| `marlin.mail.from` | | The sender of emails that don't set one |
| `marlin.mail.transport` | see above | `smtp` or `memory` |
| `marlin.mail.smtp.host`, `port`, `username`, `password` | port by `security` | The SMTP server |
| `marlin.mail.smtp.security` | `starttls` | `starttls`, `tls` or `none` |
| `marlin.mail.smtp.timeout` | `10s` | For connecting and for each answer |
| `marlin.mail.queue` | `mail` | The queue `mailer.queue(...)` uses |
| `marlin.mail.max-queued-size` | `10MB` | The largest queued email, attachments included |
| `marlin.mail.redirect-to` | | Sends every email to these addresses instead |
| `marlin.mail.memory.keep` | `100` | How many emails the memory transport keeps |
