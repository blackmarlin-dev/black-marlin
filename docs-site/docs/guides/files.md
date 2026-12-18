---
title: Files
---

# Files

Send files and large responses as streams, and limit the size of request bodies. File uploads
and the storage module are next.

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

## Request body size

Request bodies are limited to 10 MB by default. A larger one is refused with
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
