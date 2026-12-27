---
title: Files
---

# Files

Send files and large responses as streams, take uploads and forms, and keep files on disk or in
S3 behind one `Storage` API. Use it for avatars, attachments, exports and imports: anything
larger than a JSON field.

## Quick start

```bash
marlin add storage
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated src/main/resources/application-test.yml
Updated .env.example
Created src/main/java/com/example/shelf/storage/StorageModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Updated .gitignore
```

`storage/StorageModule` provides `Storage`, with files in `storage/files` until you configure S3.
A form record, a controller that stores the upload and serves it back, and a module that imports
`StorageModule`:

```java
package com.example.shelf.avatars;

import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.validation.ContentType;
import dev.blackmarlin.validation.MaxSize;
import dev.blackmarlin.validation.NotNull;

public record AvatarForm(
    @NotNull @MaxSize("2MB") @ContentType({"image/png", "image/jpeg", "image/webp"})
    Upload image) {
}
```

```java
package com.example.shelf.avatars;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.storage.Storage;

@Authenticated
@Controller("/avatars")
public class AvatarsController {

    private final Storage storage;

    public AvatarsController(Storage storage) {
        this.storage = storage;
    }

    @Post
    @Status(204)
    public void upload(@CurrentUser Principal caller, @Form AvatarForm form) {
        storage.put(key(caller), form.image());   // replaces the caller's last avatar
    }

    @Get("/me")
    public Download mine(@CurrentUser Principal caller) {
        return storage.download(key(caller));      // 404 until there's one
    }

    private static String key(Principal caller) {
        return "avatars/" + caller.subject();
    }
}
```

```java
package com.example.shelf.avatars;

import com.example.shelf.storage.StorageModule;
import dev.blackmarlin.annotations.Module;

@Module(imports = StorageModule.class, controllers = AvatarsController.class)
public final class AvatarsModule {
}
```

Import `AvatarsModule` in `AppModule`. A browser posts the form as `multipart/form-data`; a file
that isn't a PNG, JPEG or WebP, or is over 2 MB, is refused before it's stored.

## Sending a file

Return a `Download` from a route. This one writes a CSV export as it's sent, so it never sits in
memory whole:

```java
@Get("/export.csv")
public Download exportCsv(@CurrentUser Principal caller) {
    List<Bookmark> rows = service.findAll(caller.subject());
    return Download.stream("text/csv", -1, out -> {
        var csv = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        csv.println("url,title");
        for (Bookmark row : rows) {
            csv.println(quoted(row.url()) + "," + quoted(row.title()));
        }
        csv.flush();
    }).filename("bookmarks.csv");
}

private static String quoted(String value) {
    return "\"" + value.replace("\"", "\"\"") + "\"";
}
```

A `Download` can come from four sources:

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

Describe the form as a record, as `AvatarForm` above, and bind it with `@Form`. The build
generates the code that reads it (`AvatarForm_Form`), so there's no reflection.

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

## Storage

`marlin-storage` keeps files by key on local disk, in an S3 bucket or in memory, behind one
`Storage` interface. Code written against it runs on each of them, so an app can keep files in a
folder during development and in S3 in production by changing configuration. The
`StorageModule` that `marlin add storage` writes provides it with
`Storage.fromConfig(config, "files")`, which reads the settings under `marlin.storage.files`.
For a second storage, such as one for exports, provide another with its own name.

### Storing and reading files

| Method | Does |
| --- | --- |
| `put(key, upload)`, `put(key, bytes, type)`, `put(key, path)` | Stores a file, replacing any file at that key |
| `put(key, stream, length, type)` | Stores a stream without holding it in memory. Pass `-1` when the length isn't known. |
| `stat(key)`, `exists(key)` | The file's size, content type, ETag and modification time, or empty |
| `open(key)`, `open(key, offset, length)`, `bytes(key)` | Reads the file, or part of it |
| `download(key)` | The file as a response, streamed, with its type and ETag, answering `Range` and conditional requests |
| `delete(key)` | Deletes the file and says whether there was one |
| `list(prefix)` | The files whose keys start with `prefix`, in key order |
| `copy(from, to)` | Copies a file, with its content type |
| `url(key, ttl)` | A link that downloads the file without signing in, until it expires |
| `uploadUrl(key, contentType, ttl)` | A link a browser can `PUT` a file to directly |

A key is a path such as `avatars/7f3c.png`. It can't start or end with `/`, contain `//` or a
backslash, or have `.` or `..` segments, so no key reaches outside the storage. Make keys with
`Keys.unique(prefix, extension)` rather than from the user's file name, and keep them in your
tables rather than URLs. Opening or downloading a missing file throws `ObjectNotFoundException`,
which answers 404.

### Where files go

| `type` | Files go | Use it for |
| --- | --- | --- |
| `local` (default) | In a folder, one file per key: `root`, by default `storage/<name>` | One instance, or several that share a volume. Writes go to a temporary file that's moved into place, so a reader never sees half a file. |
| `s3` | In an S3 bucket: AWS S3, Cloudflare R2, MinIO, RustFS, Backblaze B2, DigitalOcean Spaces and other S3-compatible services | Several instances, containers and large files. Uploads stream; files of unknown size, or over 5 GB, go up in 8 MB parts. |
| `memory` | In memory, lost when the app stops | Tests and demos |

Local storage keeps a file's content type in an extended attribute of the file. Where the file
system has none, the type comes from the key's extension.

```yaml
marlin:
  storage:
    files:
      type: s3
      bucket: acme-files
      region: eu-west-1
      # For a service other than AWS, its endpoint, for example Cloudflare R2:
      # endpoint: https://<account>.r2.cloudflarestorage.com
      # region: auto
```

| Key, under `marlin.storage.<name>` | Default | Meaning |
| --- | --- | --- |
| `type` | `local` | `local`, `s3` or `memory` |
| `root` | `storage/<name>` | The folder of a local storage |
| `signing-key` | none | Signs the links of local and memory storages: at least 32 random characters |
| `base-url` | none | Put in front of those links, such as `https://api.example.com`. Without it they start at `/_marlin/storage/`. |
| `max-upload-size` | `100MB` | The largest file a signed upload link of a local or memory storage accepts |
| `bucket` | none | The S3 bucket; required for `s3` |
| `region` | `AWS_REGION`, then `us-east-1` | The bucket's region |
| `endpoint` | AWS | The service's URL, for services other than AWS |
| `path-style` | `true` with an endpoint | Puts the bucket in the path rather than the host name |
| `access-key`, `secret-key`, `session-token` | the AWS credentials chain | Keys for S3-compatible services. On AWS, leave them out: the chain reads `AWS_ACCESS_KEY_ID`, an EKS service account's role, `~/.aws/credentials`, an ECS task role or the EC2 instance profile, and refreshes role credentials before they expire. |

S3 errors name the setting to fix: a wrong secret, a missing bucket or a bucket in another region.

### Signed links

`url(key, ttl)` gives a link anyone can download the file from until it expires, and
`uploadUrl(key, contentType, ttl)` a link a browser can upload to without the file passing
through the app:

```java
@Post("/upload-link")
public PresignedUpload uploadLink(@CurrentUser Principal caller) {
    return storage.uploadUrl(key(caller), "image/png", Duration.ofMinutes(10));
}
```

```js
const { url, method, headers } = await fetch('/avatars/upload-link', { method: 'POST' })
  .then(r => r.json());
await fetch(url, { method, headers, body: file });   // must send the signed Content-Type
```

- **S3:** the links are S3 presigned URLs, which last at most 7 days. For uploads from a
  browser, give the bucket a CORS rule that allows `PUT` from your site.
- **Local and memory:** the links point at the app, at `/_marlin/storage/<name>`, and are signed
  with HMAC-SHA256 using `signing-key`. A download is served with a `Content-Security-Policy`
  sandbox, so a stored HTML or SVG file can't run script on the app's origin. An upload is
  stored only with the `Content-Type` it was signed for, up to `max-upload-size`, and answers
  204. Without a `signing-key`, nothing is served there.

### Signing other AWS calls

`SigV4` (`dev.blackmarlin.aws`, in marlin-aws, which marlin-storage brings) signs requests for
any AWS API, with credentials from the same chain S3 uses. With marlin-client:

```java
SigV4 aws = new SigV4(AwsCredentialsProvider.standard(), "eu-west-1", "sqs");
Http sqs = Http.builder().baseUrl("https://sqs.eu-west-1.amazonaws.com")
    .intercept(aws.interceptor()).build();
```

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
applies, and the body can be read only once. Here it goes straight into storage:

```java
@Put("/original")
@Status(204)
public void original(@CurrentUser Principal caller, Context ctx) throws IOException {
    try (InputStream in = ctx.bodyStream()) {
        storage.put(key(caller) + "-original", in, -1, "image/png");
    }
}
```

`ctx.bodyStream(limit, setting)` gives a route its own limit. A body over it is refused with 413,
naming `setting` as the key to raise.

## Testing

`marlin add storage` makes tests keep files in memory (`type: memory` in `application-test.yml`).
`TestClient.postForm` posts a form, and `TestClient.file` makes a file for it:

```java
package com.example.shelf.avatars;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class AvatarsTest {

    // The first bytes of a PNG file: enough for the type check, which reads them.
    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    @Test
    void storesTheUploadAndServesItBack(TestClient client) {
        var ada = client.as(TestUser.of("ada"));
        var form = Map.of("image", TestClient.file("me.png", "image/png", PNG));

        assertEquals(404, ada.get("/avatars/me").status());
        assertEquals(204, ada.postForm("/avatars", form).status());

        var avatar = ada.get("/avatars/me");
        assertEquals(200, avatar.status());
        assertEquals("image/png", avatar.header("Content-Type").orElseThrow());
    }

    @Test
    void refusesAFileThatIsntAnImageWhateverItsName(TestClient client) {
        var html = "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8);
        var form = Map.of("image", TestClient.file("cat.png", "image/png", html));

        var bob = client.as(TestUser.of("bob"));
        assertEquals(400, bob.postForm("/avatars", form).status());
    }

    @Test
    void refusesALargeFile(TestClient client) {
        byte[] big = Arrays.copyOf(PNG, 3 * 1024 * 1024);
        var form = Map.of("image", TestClient.file("big.png", "image/png", big));

        var cy = client.as(TestUser.of("cy"));
        assertEquals(413, cy.postForm("/avatars", form).status());
    }
}
```

- `/health/ready` checks each storage under its name: a local storage that its folder is
  writable, an S3 storage that its bucket answers.
- When a test profile uses `type: s3`, marlin-testcontainers starts an S3 server (RustFS) in
  Docker, creates the bucket, and points the storage at it. Set
  `marlin.test.storage.enabled: false` to keep your own endpoint.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `MultipartFile` with `@RequestParam` | `FileInterceptor` and `@UploadedFile()` (Multer) | An `Upload` component in a `@Form` record |
| `@ModelAttribute` form objects | A DTO with `@Body()` on a urlencoded body | `@Form` record, read by generated code |
| `ResponseEntity<Resource>` | `StreamableFile` | `Download`, with ranges and 304s built in |
| `spring.servlet.multipart.max-file-size` | Multer's `limits.fileSize` | `@MaxSize("5MB")` or `marlin.uploads.max-file-size` |
| Spring Cloud AWS `S3Template` | `@aws-sdk/client-s3` | `Storage`, the same on disk, S3 and in memory |

## When it fails

**A form field that's an object.** A form holds text and files only:

```text
AvatarForm.java:10: error: Form field 'crop' of AvatarForm can't be AvatarForm.Crop.
  Use String, a number, boolean, UUID, an enum, BigDecimal, LocalDate, LocalTime,
  LocalDateTime, Upload, or a List of one of these. Nested objects need a JSON @Body
  instead.
```

**A file in a `@Body` record**:

```text
AvatarsController.java:26: error: @Body AvatarForm has an Upload component, 'image',
  but a JSON body can't carry files. Use @Form instead of @Body; the client then sends
  multipart/form-data.
```

**A size the build can't read**:

```text
AvatarForm.java:9: error: @MaxSize("2 megabytes") on AvatarForm.image isn't a size.
  Write it like 512KB, 5MB or 2GB.
```

**An upload that fails its checks** gets a 400 or a 413 naming the field:

```text
400  image must be image/png, image/jpeg or image/webp, but 'cat.png' is text/html
413  File 'big.png' in field 'image' is larger than 2MB. Send a smaller file, or raise
     its @MaxSize.
413  The request body is larger than 10MB. Send a smaller one, or raise
     marlin.server.max-body-size.
```

**Storage settings the app can't use** stop it as it starts:

```text
ConfigException: Config key 'marlin.storage.files.type' is 's4'. Use local, s3 or
  memory.
ConfigException: Config key 'marlin.storage.files.signing-key' is too short (9
  characters). Use at least 32 random characters.
ConfigException: Storage 'files' is type s3 but has no bucket. Set
  marlin.storage.files.bucket, such as my-app-files.
```

## Related pages

- [Validation and binding](../overview/validation-and-binding.md): the other constraints a form
  can use
- [CORS and headers](../security/cors-and-headers.md): a bucket's CORS rule for browser uploads
- [Servers](../fundamentals/servers.md): ETags and conditional requests for other responses
- [Mail](mail.md): attachments
