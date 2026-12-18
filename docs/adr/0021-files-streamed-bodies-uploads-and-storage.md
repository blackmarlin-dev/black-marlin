# 0021. Files: streamed bodies, uploads, and storage

**Status:** accepted; built · **Date:** 2026-12-18

## Context
Until now both engines read the whole request body into memory, with no size limit, and sent
responses as byte arrays. That rules out uploads, file downloads and large exports, and lets
any client make the app hold a body of any size.

The user asked for a powerful file module: uploads like NestJS's, and storage on disk or on
S3-compatible services. The HTTP client ([0018](0018-http-client-generated-on-java-net-http.md))
left streamed request bodies for this step.

## Decision

### Streamed bodies (built)
- **The engine SPI streams both ways.**
  - `Exchange.bodyStream()` gives the request body as it arrives.
  - `Exchange.respond(status, headers, length, BodyWriter)` writes a body as it's sent: with
    `Content-Length` when the length is known, chunked otherwise.
  - Both are default methods that buffer, so an exchange written for tests keeps working. Both
    first-party engines override them.
- **A limit on every request body: `marlin.server.max-body-size`, 10MB by default.**
  - A declared `Content-Length` over the limit is refused before any of the body is read.
  - A chunked body is counted as it's read.
  - Either way the answer is 413, and the message names the setting. Sizes are written `512KB`,
    `10MB` or `2GB` (`Config.getSize`).
- **`Download` is the type for files and streams.**
  - A route that returns it is sent with `ctx.download(...)` in the generated wiring, instead
    of as JSON.
  - Four sources: `file(path)`, `bytes(...)`, `ranged(type, length, opener)` and
    `stream(type, length, writer)`.
  - A download that can be read from an offset answers single `Range` requests with 206, and
    `If-Range` is honoured. Several ranges get the whole body, which RFC 9110 allows.
  - ETag and `Last-Modified` give 304s.
  - `filename(...)` writes `Content-Disposition` with an ASCII fallback and the RFC 6266
    `filename*` UTF-8 form.
  - OpenAPI documents the route as an `application/octet-stream` body, with 206 and 304.
- **Streamed responses aren't kept by `@Idempotent`.** Storing them would mean buffering them.
  A retry with the same key runs the route again.

### Uploads (built)
- **`@Form` records bind forms and files; `@Body` stays JSON-only.**
  - `@Body` refuses other content types with 415. That stops other sites posting forms with
    the user's cookies, so forms get their own explicit annotation.
  - A record bound by `@Form` reads `multipart/form-data` or
    `application/x-www-form-urlencoded`.
  - Text fields convert the way query parameters do.
  - A component of type `Upload` (or `List<Upload>`) takes a file part. It's allowed only in
    `@Form` records, since JSON can't carry files.
  - The processor generates the binding, so there's no reflection, and the existing validation
    annotations apply.
  - New checks for files: `@MaxSize("5MB")`, and `@ContentType("image/*")`, which is tested
    against the file's first bytes, not the type the client claims.
- **The multipart parser is in core and streams.**
  - Small parts stay in memory; larger ones are spooled to temporary files, deleted when the
    request ends.
  - Limits are config (`marlin.uploads.*`), and every error names the key that raises it.
  - The processor writes a `<Record>_Form` reader with the record's `FormSpec`. File parts in
    fields the record doesn't declare are skipped unread, and `@MaxSize` limits are enforced
    while the file streams in.
  - The request limit grows to fit the declared files.
  - Content is sniffed from its first 512 bytes. Zip-based Office files keep their extension's
    type, and a file that starts like HTML is `text/html` whatever its name.
  - Metadata gains `bodyMedia`. OpenAPI and `marlin routes` (a BODY column) read it.

### Storage (built)
- **A new module, `marlin-storage`.** It has one `Storage` interface with three
  implementations: `LocalStorage` (a folder), `S3Storage` (AWS S3 and S3-compatible services)
  and `MemoryStorage` (tests). `Storage.fromConfig(config, name)` picks one from
  `marlin.storage.<name>.type`, so moving from disk to S3 is a config change.
- **Keys are checked paths.** A key can't be empty, absolute, have `//`, a backslash, control
  characters or `.`/`..` segments, so no key reaches outside a local root. `Keys.unique` makes
  `prefix/yyyy/MM/dd/<uuid>.ext`.
- **Local writes are atomic.** A file is written to a temporary file in the target folder and
  moved into place. Its content type is kept in a user-defined extended attribute when the file
  system has them, and otherwise comes from the extension. Deleting a file removes the folders
  it leaves empty.
- **S3 requests are signed with SigV4 in `marlin-storage`, on `java.net.http`.** The plan said a
  marlin-client interceptor, but marlin-client holds bodies as `byte[]`, and storage must stream.
  `SigV4` is public and offers `interceptor()` for marlin-client calls to other AWS APIs. It's
  tested against AWS's published signature examples.
  - Known lengths up to 5 GB go up in one streamed `PUT` (`UNSIGNED-PAYLOAD`).
  - Unknown lengths and larger files go up in 8 MB parts, hashed. A failed multipart upload is
    aborted.
  - Errors are mapped to messages that name the setting to fix: credentials, bucket, region.
  - Responses are parsed with external entities and DOCTYPEs disabled.
  - Credentials come from config or from the `AWS_*` variables, never a mix. Instance and pod
    roles aren't read yet.
- **Presigned URLs.**
  - S3 storages presign `GET` and `PUT`, for at most 7 days. Uploads sign the `Content-Type`.
  - Local and memory storages sign links with HMAC-SHA256 under `signing-key`. `StorageFeature`
    serves them at `/_marlin/storage/<name>`. Downloads carry a CSP sandbox and `nosniff`, so
    stored HTML or SVG can't run script on the app's origin. Uploads must send the signed
    content type and fit `max-upload-size`. Without a key, nothing is served.
  - `Context.bodyStream(limit, setting)` lets that route accept more than
    `marlin.server.max-body-size`.
- **Objects come back as `Download.ranged`,** so a stored video can be streamed with seeking.
- **Each storage is a health check,** under its name: a writable folder, or a bucket that answers.
- **Testing.**
  - Tests use memory storage by default.
  - For `type: s3`, `S3TestResource` in marlin-testcontainers starts RustFS in Docker and creates
    the buckets. MinIO stopped publishing container images, so the plan's MinIO isn't used.
  - `TestClient.postForm` sends forms with files.
- **CLI.** `marlin add storage` writes `storage/StorageModule`, config with `STORAGE_*`
  variables, memory storage for tests, and `/storage/` in `.gitignore`.

## Consequences
- Apps that accepted bodies over 10MB must raise `marlin.server.max-body-size`. That's
  acceptable before 1.0.
- `Context` gained `bodyStream()`, `bodyStream(limit, setting)` and `download(...)`, and the
  engine SPI gained two default methods. Third-party engines don't exist yet, so this costs nothing now.
- A handler that returns a `String` is still written as JSON. Plain text goes through
  `ctx.text(...)`. A text return type is a possible follow-up.
