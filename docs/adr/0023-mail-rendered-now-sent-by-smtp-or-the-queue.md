# 0023. Mail: rendered when written, sent over SMTP now or from the queue

**Status:** accepted; built · **Date:** 2026-12-18

## Context
The user asked for marlin-mail with first-class templates, sent through marlin-queue. Templates
([0022](0022-templates-jte-and-handlebars-behind-view.md)) and the queue
([0020](0020-queue-with-postgres-redis-and-memory-stores.md)) are built. MFA and OTP come next and
will send codes by email.

Spring has `JavaMailSender` with no queue or preview. Laravel has `Mail::send` and `Mail::queue`,
Mailables, and Mailpit for development. Rails has `deliver_now` and `deliver_later` and previews.

## Decision
- **A new module, `marlin-mail`.** It depends on core and on Angus Mail (the Jakarta Mail
  implementation). marlin-queue is `compileOnly`, and all queue code sits in one class, so apps
  without a queue never load it. Templates come in as core's `ViewRenderer`, so marlin-template
  isn't a dependency either.
- **`Email` is written, `MailMessage` is sent.**
  - `Email` is a builder: recipients, sender, subject, HTML, text, a template and its model,
    attachments, inline images and extra headers.
  - `Mailer.render` turns it into a `MailMessage` record: addresses, subject, both bodies,
    attachments, headers, a Message-ID and a date.
  - With only HTML, the text body is made from it.
  - Addresses, subjects and headers with line breaks are refused, and so are headers the other
    fields set.
- **Two ways to send.**
  - `send(email)` renders it and waits for the server.
  - `queue(email)` renders it at once, then adds the `MailMessage` to the `mail` queue. Rendering
    first means a template mistake fails at the call site, and models don't need to survive JSON.
    The job joins the transaction like any job.
  - Queued emails get 5 attempts with `exponential 30s` backoff unless `marlin.queues.mail.*`
    says otherwise. Their attachments are stored in the job, up to
    `marlin.mail.max-queued-size` (10MB).
- **Workers from code.** marlin-queue gains `Queues.worker(...)` for libraries, which works
  before or after the app starts, and the Mailer registers its worker when it's built. It also
  gains `PermanentFailure`, which fails a job without its remaining attempts.
- **SMTP through Angus Mail.**
  - Security is `starttls` (required, port 587), `tls` (465) or `none`. The certificate is checked
    against the host name. Each email opens its own connection.
  - The MIME structure is only as deep as needed: mixed for attachments, then related for inline
    images, then alternative for text and HTML.
  - 5xx answers are permanent. Connection failures, timeouts, 4xx answers and authentication
    failures are retried; a wrong password can be fixed and redeployed while the job waits.
- **`MailTransport`** is the SPI for providers' HTTP APIs, which apps can write. Every major
  provider accepts SMTP, so none ship yet.
- **Transport from config.** `marlin.mail.transport` is `smtp` or `memory`. Unset, it's `smtp` when
  a host is set, else `memory` in the dev and test profiles, and startup fails elsewhere, so
  production never drops emails silently. `marlin.mail.redirect-to` sends everything to one inbox
  for staging; the app warns when it's set in the prod profile.
- **Dev UI.**
  - A Mail section lists kept emails. Each has a preview at desktop or phone width, its text,
    headers, files and links.
  - The preview is served with a `sandbox` CSP and shown in a sandboxed iframe. `cid:` images are
    rewritten to the Dev UI's file route.
  - Clear requires the `X-Marlin-Dev` header.
- **Tests.** `mailer.memory()` gives the kept emails: `await`, `last`, `to`, `clear`.
  `MailMessage.links()` reads the HTML's links, so tests can follow verification links.
- **`marlin add mail`** writes `MailModule`. It uses the app's `Templates` and `Queues` when they
  exist, and the jte or Handlebars welcome email. It also adds the SMTP settings and `.env`
  entries, and memory in `application-test.yml`.

## Consequences
- Email in an app on Postgres is transactional and retried without new infrastructure.
- A queued email can't be re-rendered after a template fix; it's sent as it was written.
- Not yet: CSS inlining, which needs an HTML and CSS parser; DKIM signing, since providers sign;
  connection reuse for bulk sends; HTTP-API transports; bounce and complaint webhooks; and
  previews of templates with sample data.
