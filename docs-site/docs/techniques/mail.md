---
title: Mail
---

# Mail

marlin-mail sends emails: welcome messages, receipts, password resets, sign-in codes. You write an
`Email`, and `Mailer` renders it and sends it, now or through the queue after the transaction
commits.

## Quick start

```bash
marlin add mail
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated src/main/resources/application-test.yml
Updated .env.example
Created src/main/jte/emails/welcome.jte
Created src/main/java/com/example/shelf/mail/MailModule.java
Updated src/main/java/com/example/shelf/AppModule.java
```

`mail/MailModule` provides `Mailer`, and adds the SMTP settings to `application.yml` and
`.env.example`. When the app already has templates and a queue (`marlin add template`,
`marlin add queue`), the module uses them and writes a welcome email to
`src/main/jte/emails/welcome.jte` (or `templates/emails/welcome.hbs`):

```java
@Module(imports = {TemplateModule.class, QueueModule.class}, exports = Mailer.class)
public final class MailModule {

    @Provides
    static Mailer mailer(Config config, Templates templates, Queues queues) {
        return Mailer.builder().fromConfig(config).templates(templates).queues(queues)
            .build();
    }
}
```

Without them, the module builds the `Mailer` from config alone. To add them later, run
`marlin add template` or `marlin add queue`, delete `MailModule.java`, and run `marlin add mail`
again.

Import `MailModule` in the modules that send email, and inject `Mailer`. This service emails a
bookmark to a friend:

```java
package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.Mailer;
import java.util.Map;
import java.util.UUID;

@Injectable
public class BookmarkSharing {

    private final Mailer mailer;
    private final BookmarksService bookmarks;

    public BookmarkSharing(Mailer mailer, BookmarksService bookmarks) {
        this.mailer = mailer;
        this.bookmarks = bookmarks;
    }

    /** Queues the email: it's sent after the transaction commits, with retries. */
    public void share(String ownerId, UUID id, String to) {
        Bookmark bookmark = bookmarks.findById(ownerId, id);   // 404 when it isn't theirs
        mailer.queue(Email.to(to)
            .subject("A bookmark for you: " + bookmark.title())
            .template("emails/shared",
                Map.of("title", bookmark.title(), "url", bookmark.url())));
    }
}
```

Its template, `src/main/jte/emails/shared.jte`, declares what it takes:

```html
@param String title
@param String url
<!doctype html>
<html lang="en">
<body style="margin:0;padding:24px;font-family:Helvetica,Arial,sans-serif;color:#1f2937">
  <p style="margin:0 0 16px">Someone on Shelf thought you'd like this:</p>
  <p style="margin:0 0 24px">
    <a href="${url}" style="color:#1d4ed8;font-weight:600">${title}</a>
  </p>
</body>
</html>
```

- **Templates.** HTML bodies come from the app's [templates](templates.md), jte or Handlebars.
  The plain-text version is made from the HTML.
- **The queue.** `mailer.queue(...)` sends from the [queue](queues.md): after the transaction
  commits, with retries when the mail server is down.
- **SMTP.** Emails go to your provider's SMTP server. Amazon SES, SendGrid, Postmark, Resend,
  Mailgun and Google Workspace all accept SMTP.
- **Development and tests.** Without an SMTP server, emails are kept in memory. The
  [Dev UI](../fundamentals/dev-mode.md) shows them with a preview, and tests read them back.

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

The queued job holds the finished email, so a template edited later doesn't change emails
already queued. Attachments are stored in the job too: queued emails over
`marlin.mail.max-queued-size` (10MB) are refused, so link to large files with
[`storage.url(key, ttl)`](files.md#storage) instead.

Job options go in the second argument:

```java
mailer.queue(email, job -> job.id("share:" + id + ":" + to)
    .delay(Duration.ofMinutes(10)));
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

## Testing

`marlin add mail` sets `marlin.mail.transport: memory` in `application-test.yml`. Tests take
`Mailer` as a parameter and read the emails with `mailer.memory()`:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.mail.MailMessage;
import dev.blackmarlin.mail.Mailer;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarkSharingTest {

    @Test
    void sharingABookmarkEmailsItsLink(TestClient client, Mailer mailer) {
        var fay = signedIn(client, "fay@mail.test");
        var jdk = Map.of("url", "https://openjdk.org", "title", "OpenJDK");
        Bookmark saved = fay.post("/bookmarks", jdk).json(Bookmark.class);

        var to = Map.of("to", "gus@example.com");
        assertEquals(202, fay.post("/bookmarks/" + saved.id() + "/share", to).status());

        MailMessage mail =
            mailer.memory().await("gus@example.com", Duration.ofSeconds(10));
        assertEquals("A bookmark for you: OpenJDK", mail.subject());
        assertEquals(List.of("https://openjdk.org"), mail.links());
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

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `spring-boot-starter-mail` and `JavaMailSender` | `@nestjs-modules/mailer` (Nodemailer) | `marlin add mail` and `Mailer` |
| `MimeMessageHelper` | `sendMail({ to, subject, template, context })` | `Email.to(...).subject(...).template(...)` |
| Thymeleaf or FreeMarker for the body | Handlebars, Pug or EJS | jte or Handlebars, the app's own templates |
| `@Async`, or a message broker, to send later | A Bull queue | `mailer.queue(...)`, after the commit, with retries |
| GreenMail in tests | A mocked transport | `mailer.memory()` |

## When it fails

**No mail server outside dev and test** stops the app as it starts:

```text
ConfigException: Emails have nowhere to go: set marlin.mail.smtp.host (SMTP_HOST) to
  your mail server, or marlin.mail.transport: memory to keep them in memory.
```

**A template name that doesn't exist** fails when the email is queued, so the request answers
500 and the log says:

```text
TemplateException: No template 'emails/share': create src/main/jte/emails/share.jte, or
  fix the name. Built apps use the templates the jte Gradle plugin compiled; rebuild
  after adding one.
```

**A subject with a line break**, such as one built from a form field:

```text
IllegalArgumentException: A subject is one line; remove the line break from "A bookmark
  for you:
  JDK 25".
```

**A key missing from the model** isn't an error. jte gives the missing `@param` the value
`null`, so the email goes out with an empty link. Pass every `@param` the template declares;
the test above catches a missing one, because it checks the link.

## Related pages

- [Templates](templates.md): jte and Handlebars, which render the HTML
- [Queues](queues.md): the `mail` queue, its retries and failed jobs
- [One-time codes](../security/one-time-codes.md): sign-in codes sent by email
- [Files](files.md): links to large files instead of attachments
- [Push messages (FCM)](push-messages.md): notifications to phones and browsers
- [Notifications](notifications.md): email beside the inbox and push, with each account's settings
