---
title: Files
---

# Files

Send files and large responses as streams, take uploads and forms, keep files on disk or in S3
with one API, and limit the size of request bodies.

## Sending a file

Return a `Download` from a route:

```java
import dev.blackmarlin.core.http.Download;

@Authenticated
@Controller("/invoices")
public class InvoicesController {

    private final InvoiceFiles invoices;   // your own service that renders PDFs

    public InvoicesController(InvoiceFiles invoices) {
        this.invoices = invoices;
    }

    @Get("/{id}.pdf")
    public Download invoice(@Param UUID id) {
        return Download.file(invoices.pdfPath(id)).filename("invoice-" + id + ".pdf");
    }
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

@Authenticated
@Controller("/avatars")
public class AvatarsController {

    private static final Path AVATARS_DIR = Path.of("data/avatars");

    private final Avatars avatars;   // your own repository

    public AvatarsController(Avatars avatars) {
        this.avatars = avatars;
    }

    @Post
    @Status(201)
    public Avatar upload(@Form NewAvatar form, @CurrentUser User user) {
        Path target = AVATARS_DIR.resolve(user.id() + "." + form.image().extension());
        Path saved = form.image().transferTo(target);
        return avatars.save(user, form.caption(), saved);
    }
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

## Storage

`marlin-storage` keeps files by key on local disk, in an S3 bucket or in memory, behind one
`Storage` interface. Code written against it runs on each of them, so an app can keep files in a
folder during development and in S3 in production by changing config. `marlin add storage` adds
it, with this module:

```java
@Module(exports = Storage.class)
public final class StorageModule {

    @Provides
    static Storage storage(Config config) {
        return Storage.fromConfig(config, "files");   // settings under marlin.storage.files
    }
}
```

### Storing and serving files

```java
public record AvatarForm(@MaxSize("2MB") @ContentType("image/*") Upload image) {
}

@Controller("/users")
public class UserAvatarsController {

    private final Storage storage;   // from the provider above
    private final Users users;       // your own repository

    public UserAvatarsController(Storage storage, Users users) {
        this.storage = storage;
        this.users = users;
    }

    @Put("/{id}/avatar")
    @Authenticated
    public void upload(@Param UUID id, @Form AvatarForm form) {
        // such as avatars/2026/12/18/<uuid>.png
        String key = Keys.unique("avatars", form.image().extension());
        storage.put(key, form.image());
        users.setAvatarKey(id, key);
    }

    @Get("/{id}/avatar")
    @Public
    public Download avatar(@Param UUID id) {
        // 404 when missing; Range requests and 304s work
        return storage.download(users.avatarKey(id));
    }
}
```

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
@Post("/{id}/avatar-upload")
@Authenticated
public PresignedUpload avatarUpload(@Param UUID id) {
    return storage.uploadUrl("avatars/" + id + ".png", "image/png", Duration.ofMinutes(10));
}
```

```js
const { url, method, headers } = await fetch(`/users/${id}/avatar-upload`, { method: 'POST' }).then(r => r.json());
await fetch(url, { method, headers, body: file });   // must send the signed Content-Type
```

- **S3:** the links are S3 presigned URLs, which last at most 7 days. For uploads from a
  browser, give the bucket a CORS rule that allows `PUT` from your site.
- **Local and memory:** the links point at the app, at `/_marlin/storage/<name>`, and are signed
  with HMAC-SHA256 using `signing-key`. A download is served with a `Content-Security-Policy`
  sandbox, so a stored HTML or SVG file can't run script on the app's origin. An upload is
  stored only with the `Content-Type` it was signed for, up to `max-upload-size`, and answers
  204. Without a `signing-key`, nothing is served there.

### Health and tests

- `/health/ready` checks each storage under its name: a local storage that its folder is
  writable, an S3 storage that its bucket answers.
- `marlin add storage` makes tests keep files in memory (`type: memory` in
  `application-test.yml`).
- When a test profile uses `type: s3`, marlin-testcontainers starts an S3 server (RustFS) in
  Docker, creates the bucket, and points the storage at it. Set
  `marlin.test.storage.enabled: false` to keep your own endpoint.
- `TestClient.postForm(path, fields)` posts a form with files:

```java
client.postForm("/avatars", Map.of("image", TestClient.file("me.png", "image/png", bytes)));
```

### Signing other AWS calls

`SigV4` (`dev.blackmarlin.aws`, in marlin-aws, which marlin-storage brings) signs requests for
any AWS API, with credentials from the same chain S3 uses. With marlin-client:

```java
SigV4 aws = new SigV4(AwsCredentialsProvider.standard(), "eu-west-1", "sqs");
Http sqs = Http.builder().baseUrl("https://sqs.eu-west-1.amazonaws.com").intercept(aws.interceptor()).build();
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
applies, and the body can be read only once:

```java
@Put("/imports/{id}")
@Authenticated
public void upload(@Param UUID id, Context ctx) throws IOException {
    try (InputStream in = ctx.bodyStream()) {
        imports.save(id, in);   // imports: the controller's own service
    }
}
```

`ctx.bodyStream(limit, setting)` gives a route its own limit. A body over it is refused with 413,
naming `setting` as the key to raise.
