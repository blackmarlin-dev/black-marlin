---
title: Uploads to S3
description: Browsers upload files straight to an S3 bucket with presigned links; the app records each file in Postgres and hands out short-lived download links.
---

# Uploads to S3

This recipe builds an expense-receipts API. A user's browser uploads a receipt, a PDF or a
photo, straight to an S3 bucket, so the file never passes through the app. The app records
each receipt in Postgres, checks that the file arrived and has the size it was announced with,
and serves it back through a download link that expires after five minutes. An hourly job
clears out uploads that were started and never finished.

The same code runs on AWS S3, Cloudflare R2, MinIO, RustFS and other S3-compatible services. The
tests run it against a real S3 API in Docker.

You'll use:

- `Storage.uploadUrl` and `Storage.url` from marlin-storage ([files](../techniques/files.md));
- `Response.seeOther` for the download redirect ([controllers](../overview/controllers.md));
- `@Every` for the clean-up job ([scheduled jobs](../techniques/scheduler.md));
- marlin-testcontainers, which starts RustFS for a test profile with `type: s3`.

## Create the app

```bash
marlin new receipts --package com.example.receipts --db postgres --features security
cd receipts
marlin add storage
marlin add scheduler
marlin g res receipts
```

`marlin add storage` writes `StorageModule`, which provides `Storage` from the settings under
`marlin.storage.files`, and `marlin add scheduler` adds the job runner with a lock, so that each
run happens on one instance.

## How an upload goes

1. The browser posts the file's name, type and size. The app records a receipt that is waiting
   for its file and answers with a presigned link.
2. The browser `PUT`s the file to that link, straight to the bucket.
3. The browser posts `/receipts/{id}/complete`. The app looks the file up in the bucket,
   checks its size and marks the receipt stored.
4. `GET /receipts/{id}/file` answers 303 with a download link that lasts five minutes.

The app never holds the file, so a 10 MB receipt costs it a few small requests, whether the app
runs on one instance or twenty.

## The entity and table

```java title="src/main/java/com/example/receipts/receipts/entity/Receipt.java"
/** An expense receipt: who sent it, what the file is, and where storage keeps it. */
@Table("receipts")
public record Receipt(
    @Id UUID id,
    String owner,
    String fileName,
    String contentType,
    long size,
    String fileKey,
    ReceiptStatus status,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static Receipt awaiting(String owner, String fileName, String contentType,
            long size, String fileKey) {
        return new Receipt(null, owner, fileName, contentType, size, fileKey,
            ReceiptStatus.AWAITING_UPLOAD, 0, null, null);
    }

    public Receipt stored() {
        return new Receipt(id, owner, fileName, contentType, size, fileKey,
            ReceiptStatus.STORED, version, createdAt, updatedAt);
    }
}
```

`ReceiptStatus` is an enum with `AWAITING_UPLOAD` and `STORED`. The table keeps the storage key,
never a URL: links expire, and the bucket can move.

```sql title="src/main/resources/db/migration/V1__create_receipts.sql"
create table receipts (
    id            uuid primary key,
    owner         varchar(200) not null,
    file_name     varchar(200) not null,
    content_type  varchar(100) not null,
    size          bigint not null,
    file_key      varchar(300) not null unique,
    status        varchar(20) not null,
    version       bigint not null default 0,
    created_at    timestamp with time zone not null default now(),
    updated_at    timestamp with time zone not null default now()
);

create index receipts_owner_created on receipts (owner, created_at);
```

## What the browser sends

The request is validated before anything is recorded or signed:

```java title="src/main/java/com/example/receipts/receipts/dto/CreateReceiptRequest.java"
package com.example.receipts.receipts.dto;

import dev.blackmarlin.validation.Max;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Pattern;
import dev.blackmarlin.validation.Positive;
import dev.blackmarlin.validation.Size;

/** What the browser knows about the file before it uploads it. */
public record CreateReceiptRequest(
    @NotBlank @Size(max = 200) String fileName,
    @Pattern(regexp = "application/pdf|image/jpeg|image/png",
        message = "must be a PDF, JPEG or PNG") String contentType,
    @Positive @Max(value = 10_485_760, message = "must be at most 10 MB") long size) {
}
```

The size limit here is a promise from the browser, since a presigned `PUT` doesn't limit what's
sent. `complete` checks the size of the file that actually arrived.

## The service

```java title="src/main/java/com/example/receipts/receipts/service/ReceiptsService.java"
@Injectable
public class ReceiptsService {

    static final Duration UPLOAD_TIME = Duration.ofMinutes(10);
    static final Map<String, String> EXTENSIONS =
        Map.of("application/pdf", "pdf", "image/jpeg", "jpg", "image/png", "png");

    private final ReceiptsRepository repository;
    private final Storage storage;

    public ReceiptsService(ReceiptsRepository repository, Storage storage) {
        this.repository = repository;
        this.storage = storage;
    }

    public List<Receipt> mine(String owner) {
        return repository.findByOwnerOrderByCreatedAtDesc(owner);
    }

    /** Records the receipt and signs a link the browser uploads the file to. */
    public NewUpload start(String owner, CreateReceiptRequest request) {
        String key = Keys.unique("receipts", EXTENSIONS.get(request.contentType()));
        Receipt receipt = repository.insert(Receipt.awaiting(owner, request.fileName(),
            request.contentType(), request.size(), key));
        var upload = storage.uploadUrl(key, request.contentType(), UPLOAD_TIME);
        return new NewUpload(receipt, upload);
    }

    /** Called once the upload finished: checks the file is there and its size. */
    public Receipt complete(String owner, UUID id) {
        Receipt receipt = find(owner, id);
        if (receipt.status() == ReceiptStatus.STORED) {
            return receipt;
        }
        var file = storage.stat(receipt.fileKey())
            .orElseThrow(() -> HttpStatusException.conflict("Receipt " + id
                + " has no file yet. PUT it to the upload link, then complete it."));
        if (file.size() != receipt.size()) {
            storage.delete(receipt.fileKey());
            throw HttpStatusException.conflict("The uploaded file has " + file.size()
                + " bytes, but receipt " + id + " was started for " + receipt.size()
                + ". Upload it again.");
        }
        return repository.update(receipt.stored());
    }

    /** A link that downloads the file for five minutes, without signing in. */
    public URI downloadLink(String owner, UUID id) {
        Receipt receipt = find(owner, id);
        if (receipt.status() != ReceiptStatus.STORED) {
            throw HttpStatusException.conflict("Receipt " + id + " has no file yet.");
        }
        return storage.url(receipt.fileKey(), Duration.ofMinutes(5));
    }

    public void delete(String owner, UUID id) {
        Receipt receipt = find(owner, id);
        storage.delete(receipt.fileKey());
        repository.deleteById(receipt.id());
    }

    private Receipt find(String owner, UUID id) {
        return repository.findByIdAndOwner(id, owner)
            .orElseThrow(() -> new ReceiptNotFoundException(id));
    }
}
```

- `Keys.unique("receipts", "pdf")` makes a key such as
  `receipts/2026/12/27/d208e34b-d885-4ca8-af6d-532ad490473a.pdf`. The user's file name is kept
  in the table, not in the key, so it can't collide or reach outside the folder.
- `uploadUrl` signs the `Content-Type`, so the browser must send the type it announced. S3
  refuses any other.
- `NewUpload` is `record NewUpload(Receipt receipt, PresignedUpload upload)`.

## The controller

```java title="src/main/java/com/example/receipts/receipts/controller/ReceiptsController.java"
@Authenticated
@Controller("/receipts")
public class ReceiptsController {

    private final ReceiptsService service;

    public ReceiptsController(ReceiptsService service) {
        this.service = service;
    }

    @Get
    public List<Receipt> mine(@CurrentUser Principal caller) {
        return service.mine(caller.subject());
    }

    @Post
    @Status(201)
    public NewUpload start(@CurrentUser Principal caller,
            @Body CreateReceiptRequest request) {
        return service.start(caller.subject(), request);
    }

    @Post("/{id}/complete")
    public Receipt complete(@CurrentUser Principal caller, @Param UUID id) {
        return service.complete(caller.subject(), id);
    }

    @Get("/{id}/file")
    @Status(303)
    public Response<Void> file(@CurrentUser Principal caller, @Param UUID id) {
        return Response.seeOther(service.downloadLink(caller.subject(), id).toString());
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@CurrentUser Principal caller, @Param UUID id) {
        service.delete(caller.subject(), id);
    }
}
```

The download route returns `Response<Void>` and lists `@Status(303)`, so OpenAPI and the
TypeScript client know it redirects. A 303 rather than the file itself means the bytes come from
the bucket, not from the app.

`POST /receipts` answers with the receipt and the link: `upload.url` is the presigned S3 URL
(with `X-Amz-Signature` and `X-Amz-Expires=600` in its query), `upload.method` is `PUT`,
`upload.headers` is `{"Content-Type": "application/pdf"}`, and `upload.expires` is when the
link stops working.

## In the browser

```js
const started = await fetch("/receipts", {
  method: "POST",
  headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
  body: JSON.stringify({ fileName: file.name, contentType: file.type, size: file.size }),
}).then(r => r.json());

const { url, method, headers } = started.upload;
await fetch(url, { method, headers, body: file });   // straight to the bucket

await fetch(`/receipts/${started.receipt.id}/complete`, {
  method: "POST",
  headers: { Authorization: `Bearer ${token}` },
});
```

The bucket must allow that `PUT` from your site. On AWS, give it a CORS rule:

```json
[
  {
    "AllowedOrigins": ["https://app.example.com"],
    "AllowedMethods": ["PUT"],
    "AllowedHeaders": ["content-type"],
    "MaxAgeSeconds": 3600
  }
]
```

Downloads need no CORS rule, because the browser follows the 303 as a normal navigation.

## Clean up abandoned uploads

A user can start an upload and close the tab. The job removes those receipts after a day, along
with any file that did arrive:

```java title="src/main/java/com/example/receipts/receipts/service/AbandonedUploads.java"
/** Removes receipts whose upload never completed, and any file they left behind. */
@Injectable
public class AbandonedUploads {

    private final ReceiptsRepository repository;
    private final Storage storage;

    public AbandonedUploads(ReceiptsRepository repository, Storage storage) {
        this.repository = repository;
        this.storage = storage;
    }

    @Every("1h")
    public void hourly() {
        removeStartedBefore(Instant.now().minus(Duration.ofDays(1)));
    }

    public int removeStartedBefore(Instant cutoff) {
        var stale = repository.findByStatusAndCreatedAtBefore(
            ReceiptStatus.AWAITING_UPLOAD, cutoff);
        for (Receipt receipt : stale) {
            storage.delete(receipt.fileKey());
            repository.deleteById(receipt.id());
        }
        return stale.size();
    }
}
```

Add `AbandonedUploads` to the `providers` of `ReceiptsModule`, and import `StorageModule` there
too. Jobs are off in the test profile, so tests call `removeStartedBefore` themselves.

## Configure the bucket

In production, set the storage type and bucket. On AWS, leave the keys out: the credentials
chain finds the EKS service account's role, the ECS task role or the instance profile.

```bash title=".env (or the deployment's environment)"
STORAGE_TYPE=s3
STORAGE_BUCKET=acme-receipts
STORAGE_REGION=eu-west-1
```

For Cloudflare R2, also set `STORAGE_ENDPOINT=https://<account>.r2.cloudflarestorage.com`,
`STORAGE_REGION=auto`, and the R2 token's `STORAGE_ACCESS_KEY` and `STORAGE_SECRET_KEY`.
`/health/ready` checks that the bucket answers.

## Test against S3

Set the test profile to `type: s3`. marlin-testcontainers then starts RustFS in Docker, creates
the bucket and points the storage at it, so the tests sign and use real S3 links:

```yaml title="src/main/resources/application-test.yml"
marlin:
  storage:
    files:
      type: s3
      bucket: receipts
```

The test plays the browser with `java.net.http.HttpClient`. `PresignedUpload` is in
`dev.blackmarlin.storage`:

```java title="src/test/java/com/example/receipts/receipts/controller/ReceiptsTest.java"
/** Against a real S3 API: marlin-testcontainers runs RustFS in Docker for type s3. */
@MarlinTest(AppModule.class)
class ReceiptsTest {

    static final byte[] PDF = "%PDF-1.7\n% taxi\n".getBytes(StandardCharsets.US_ASCII);
    static final HttpClient BROWSER = HttpClient.newHttpClient();

    static Map<String, Object> pdf(String name, long size) {
        return Map.of("fileName", name, "contentType", "application/pdf", "size", size);
    }

    /** What the browser does with the link: PUT the file with the signed headers. */
    static int put(PresignedUpload upload, byte[] content) throws Exception {
        var request = HttpRequest.newBuilder(upload.url())
            .method(upload.method(), BodyPublishers.ofByteArray(content));
        upload.headers().forEach(request::header);
        return BROWSER.send(request.build(), BodyHandlers.discarding()).statusCode();
    }

    @Test
    void theFileGoesStraightToStorage(TestClient client) throws Exception {
        var ada = client.as(TestUser.of("ada"));
        var started = ada.post("/receipts", pdf("taxi.pdf", PDF.length));
        assertEquals(201, started.status(), started.body());
        NewUpload upload = started.json(NewUpload.class);
        String path = "/receipts/" + upload.receipt().id();

        assertEquals(200, put(upload.upload(), PDF));
        var completed = ada.post(path + "/complete", Map.of());
        assertEquals(ReceiptStatus.STORED, completed.json(Receipt.class).status());

        var file = ada.get(path + "/file");
        assertEquals(303, file.status());
        var link = URI.create(file.header("Location").orElseThrow());
        var download = BROWSER.send(HttpRequest.newBuilder(link).build(),
            BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        assertArrayEquals(PDF, download.body());
    }

    @Test
    void completingBeforeTheUploadIsAConflict(TestClient client) {
        var ada = client.as(TestUser.of("ada"));
        var upload = ada.post("/receipts", pdf("hotel.pdf", 100)).json(NewUpload.class);

        String path = "/receipts/" + upload.receipt().id();

        var early = ada.post(path + "/complete", Map.of());
        assertEquals(409, early.status());
        assertTrue(early.body().contains("has no file yet"), early.body());
    }

    @Test
    void aFileOfAnotherSizeIsRefusedAndRemoved(TestClient client) throws Exception {
        var ada = client.as(TestUser.of("ada"));
        var upload = ada.post("/receipts", pdf("lunch.pdf", 10)).json(NewUpload.class);
        assertEquals(200, put(upload.upload(), PDF));

        String path = "/receipts/" + upload.receipt().id();
        var completed = ada.post(path + "/complete", Map.of());
        assertEquals(409, completed.status());
        assertTrue(completed.body().contains("Upload it again"), completed.body());
    }

    @Test
    void anotherUserCantSeeOrDownloadIt(TestClient client) {
        var upload = client.as(TestUser.of("ada"))
            .post("/receipts", pdf("taxi.pdf", PDF.length)).json(NewUpload.class);

        var bob = client.as(TestUser.of("bob"));
        String path = "/receipts/" + upload.receipt().id();
        assertEquals(404, bob.get(path + "/file").status());
        assertEquals("[]", bob.get("/receipts").body());
    }

    @Test
    void onlyPdfJpegAndPngAreAccepted(TestClient client) {
        var exe = Map.of("fileName", "setup.exe",
            "contentType", "application/x-msdownload", "size", 1000);
        var refused = client.as(TestUser.of("ada")).post("/receipts", exe);
        assertEquals(400, refused.status());
        assertTrue(refused.body().contains("must be a PDF, JPEG or PNG"), refused.body());
    }
}
```

The job's test injects the service, the job, the repository and `Storage` as parameters:

```java title="src/test/java/com/example/receipts/receipts/service/AbandonedUploadsTest.java"
@MarlinTest(AppModule.class)
class AbandonedUploadsTest {

    @Test
    void removesUploadsThatNeverCompleted(ReceiptsService receipts, AbandonedUploads job,
            ReceiptsRepository repository, Storage storage) {
        var request = new CreateReceiptRequest("taxi.pdf", "application/pdf", 3);
        var started = receipts.start("ada", request).receipt();
        storage.put(started.fileKey(), new byte[] {1, 2, 3}, "application/pdf");

        assertEquals(0, job.removeStartedBefore(Instant.now().minus(Duration.ofDays(1))));
        // A minute ahead, so the new receipt counts whatever the database's clock says.
        assertTrue(job.removeStartedBefore(Instant.now().plusSeconds(60)) >= 1);
        assertTrue(repository.findById(started.id()).isEmpty());
        assertFalse(storage.exists(started.fileKey()));
    }
}
```

To keep tests in memory instead, which is faster and needs no Docker, use `type: memory` with a
`signing-key`. The links then point at the app, which serves them itself.

## Coming from Spring or NestJS

| You might use | Here |
| --- | --- |
| `S3Presigner.presignPutObject` (AWS SDK v2) or Spring Cloud AWS `S3Template` | `storage.uploadUrl(key, contentType, ttl)` |
| `getSignedUrl` from `@aws-sdk/s3-request-presigner` | `storage.url(key, ttl)` |
| `ResponseEntity.status(303).location(...)` or `@Redirect()` | `Response.seeOther(url)` with `@Status(303)` |
| LocalStack or MinIO set up by hand in tests | `type: s3` in the test profile |

## When it fails

- **Completing before the upload:** 409, "Receipt 01a2b6a5-... has no file yet. PUT it to the
  upload link, then complete it."
- **A file of another size:** the file is deleted and the answer is 409, "The uploaded file has
  16 bytes, but receipt 01a2b6a5-... was started for 10. Upload it again."
- **Another type:** a 400 whose `errors` say `contentType` must be a PDF, JPEG or PNG. A browser
  that announces a PDF and then sends another `Content-Type` is refused by S3 with a 403, since
  that header is signed.
- **The link expired:** S3 answers 403. Start the upload again.
- **The browser's PUT is blocked by CORS:** the bucket has no CORS rule for your site's origin,
  or it doesn't allow `PUT` and the `content-type` header.
- **Storage settings the app can't use** stop it at startup, for example "Storage 'files' is
  type s3 but has no bucket. Set marlin.storage.files.bucket, such as my-app-files."

## Related pages

- [Files](../techniques/files.md): every `Storage` method, settings and signed links
- [Scheduled jobs](../techniques/scheduler.md)
- [Controllers: choosing the status as the route runs](../overview/controllers.md)
- [Testing](../overview/testing.md)
