---
title: Files
---

# Files

Send files and large responses as streams, take uploads and forms, and limit the size of request
bodies. A storage module for disk and S3-compatible services is next.

## Sending a file

Return a `Download` from a route:

```java
import dev.blackmarlin.core.http.Download;

@Get("/invoices/{id}.pdf")
@Authenticated
public Download invoice(@Param UUID id) {
    return Download.file(invoices.pdfPath(id)).filename("invoice-" + id + ".pdf");
}
```

Marlin sends the file as it reads it, so a large file never sits in memory whole. A `Download`
can come from four sources:

| Source | Use it for | Range requests |
| --- | --- | --- |
| `Download.file(path)` | A file on disk. The content type comes from its extension. | Yes |
| `Download.bytes(body, contentType)` | Bytes you already have | Yes |
| `Download.ranged(contentType, length, (offset, count) -> stream)` | A body you can open at any offset, such as an object in storage | Yes |
| `Download.stream(contentType, length, out -> ...)` | A body written as it's sent, such as a CSV export or a zip built on the fly. Pass `-1` as the length when you don't know it; the body is then sent chunked. | No |

You can also send one from a handler that takes the context, with `ctx.download(download)`.

### Headers

| Method | Effect |
| --- | --- |
| `.filename("Résumé.pdf")` | The browser saves the file under this name. Any characters work: Marlin writes both an ASCII fallback and the UTF-8 name. |
| `.inline()` | Shows the file in the browser when it can, such as a PDF or an image |
| `.contentType("image/webp")` | Replaces the content type |
| `.etag("v42")` | The version that `If-None-Match` and `If-Range` compare. Quotes are added for you. |
| `.lastModified(instant)` | The date that `If-Modified-Since` compares |
| `.cacheControl("public, max-age=31536000, immutable")` | Sets `Cache-Control` |

`Download.file` sets the ETag and `Last-Modified` from the file's size and modification time.

### What clients get

- **Conditional requests.** When the client's `If-None-Match` or `If-Modified-Since` matches,
  the response is `304 Not Modified`, with no body.
- **Range requests.** A download that can be read from an offset answers `Range: bytes=...`
  with `206 Partial Content` and `Content-Range`. Video players use this to seek, and download
  managers use it to resume.
  - A range that starts past the end gets `416` with `Content-Range: bytes */<size>`.
  - If `If-Range` names an older version, the client gets the whole file.
  - A request for several ranges also gets the whole file.
- **`HEAD`** gets the headers without the body.

`@Idempotent` routes don't keep downloads for replays: a retry with the same key runs the
route again.

In OpenAPI, a route that returns `Download` is documented with an
`application/octet-stream` body, plus 206 and 304 responses.

## Uploads and forms

Describe the form as a record and bind it with `@Form`:

```java
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.validation.*;

public record NewAvatar(
    @NotBlank @Size(max = 80) String caption,
    @NotNull @MaxSize("5MB") @ContentType({"image/png", "image/jpeg", "image/webp"}) Upload image) {
}

@Post("/avatars")
@Status(201)
@Authenticated
public Avatar upload(@Form NewAvatar form, @CurrentUser User user) {
    Path saved = form.image().transferTo(avatarsDir.resolve(user.id() + "." + form.image().extension()));
    return avatars.save(user, form.caption(), saved);
}
```

The build generates the code that reads the form (`NewAvatar_Form`), so there's no reflection.

### Component types

Each component reads the field with its name.

| Component type | Reads |
| --- | --- |
| `String`, `int`/`Integer`, `long`, `double`, `boolean`, `UUID`, an enum, `BigDecimal` | A text field |
| `LocalDate`, `LocalTime`, `LocalDateTime` | What `<input type="date">`, `time` and `datetime-local` send |
| `List<String>`, or a `List` of another type above | A field that repeats, such as checkboxes with one name |
| `Upload` | One file |
| `List<Upload>` | Several files in one field. `@Size(max = 5)` limits how many. |

Forms follow HTML's habits:

- An empty input is `null`, not a 400; use `@NotNull` or `@NotBlank` to require it.
- A ticked checkbox sends `on`, and an unticked one sends nothing, so a missing `boolean` is
  `false`.
- An empty file input is no file.

Nested objects don't fit in a form. The build tells you to use a JSON `@Body` for those.

### Checks on files

| Annotation | Checks |
| --- | --- |
| `@MaxSize("5MB")` | The file's size, checked while it arrives: a larger file gets 413 before it's stored. It replaces `marlin.uploads.max-file-size` for this field, higher or lower, and the request size limit grows to fit. |
| `@ContentType("image/*")` | The file's real type, read from its first bytes, not the type the client claims. A file named `cat.png` that contains HTML is `text/html` and fails `image/*`. Formats without a signature, such as CSV, are recognised by their extension. |

All the other constraints work as they do for a JSON body. A form that fails them gets a 400
listing every invalid field.

### Upload

| Method | Gives |
| --- | --- |
| `filename()` | The user's file name, made safe: no folders, control characters or leading dots. Prefer your own name or key when saving. |
| `extension()` | `png`, in lower case |
| `contentType()` | The detected type. `claimedContentType()` is what the client sent. |
| `size()` | Bytes |
| `open()`, `bytes()`, `text()` | The content |
| `transferTo(path)` | Saves the file, moving it rather than copying when it's already on disk |

An upload lives only as long as its request. Small files are held in memory, and larger ones in a
temporary file that's deleted when the response has been sent. Save it, or put it in storage,
before the route returns. Don't hand an `Upload` to a background job.

### Why `@Form` and not `@Body`

- `@Body` accepts only JSON, and answers 415 for anything else. A page on another site can't
  send JSON with the user's cookies, but it can post a form. That's why forms have their own
  annotation.
- With cookie sessions, check the CSRF token on routes that take `@Form`.
- With bearer tokens there's no such risk: another site can't attach the token.

Without a record, `ctx.form()` gives the fields and files as `FormData`.

### Upload settings

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.uploads.max-file-size` | `10MB` | Largest file, unless the field has `@MaxSize` |
| `marlin.uploads.max-request-size` | `50MB` | Largest multipart request. Raised automatically to fit the files `@MaxSize` declares. |
| `marlin.uploads.max-field-size` | `1MB` | Largest text field |
| `marlin.uploads.max-parts` | `100` | Most fields and files in one request |
| `marlin.uploads.memory-threshold` | `64KB` | Files larger than this go to a temporary file |
| `marlin.uploads.temp-dir` | the system's | Where temporary files go |

A file part in a field the record doesn't declare is skipped without being stored. In OpenAPI,
a `@Form` route is documented as `multipart/form-data` when it takes files, and
`application/x-www-form-urlencoded` otherwise, with `Upload` fields as binary.

## Request body size

Request bodies other than multipart uploads are limited to 10 MB by default. A larger one is refused with
`413 Content Too Large`, and the error names the setting to raise:

```yaml
marlin:
  server:
    max-body-size: 25MB   # B, KB, MB, GB or TB; 1 KB is 1,024 bytes
```

- When the request declares its size with `Content-Length`, it's refused before any of it is read.
- A body sent without `Content-Length` (chunked) is counted as it's read.

### Reading a large body as a stream

`ctx.bodyStream()` reads the body as it arrives instead of holding it in memory. The same limit
applies, and the body can be read only once:

```java
@Put("/imports/{id}")
@Authenticated
public void upload(@Param UUID id, Context ctx) throws IOException {
    try (InputStream in = ctx.bodyStream()) {
        imports.save(id, in);
    }
}
```
