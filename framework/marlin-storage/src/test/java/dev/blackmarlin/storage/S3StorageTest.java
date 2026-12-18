package dev.blackmarlin.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.testcontainers.S3TestResource;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The contract on an S3 server (RustFS) in Docker, and S3's own URLs and errors. */
class S3StorageTest extends StorageContract {

    static String endpoint;

    @BeforeAll
    static void server() {
        endpoint = S3TestResource.endpoint("marlin-storage-test");
    }

    static Config config(String... extra) {
        String[] base = {"--marlin.storage.files.type=s3", "--marlin.storage.files.bucket=marlin-storage-test",
            "--marlin.storage.files.endpoint=" + endpoint, "--marlin.storage.files.access-key=" + S3TestResource.accessKey(),
            "--marlin.storage.files.secret-key=" + S3TestResource.secretKey()};
        String[] args = java.util.stream.Stream.concat(java.util.Arrays.stream(base), java.util.Arrays.stream(extra))
            .toArray(String[]::new);
        return Config.load(Path.of("build/no-config"), args, Map.of(), S3StorageTest.class.getClassLoader());
    }

    @Override
    Storage storage() {
        return Storage.fromConfig(config(), "files");
    }

    @Test
    void presignedUrlsDownloadAndUploadWithoutCredentials() throws Exception {
        storage.put(dir + "shared.txt", utf8("shared"), "text/plain");
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> got = http.send(HttpRequest.newBuilder(storage.url(dir + "shared.txt", Duration.ofMinutes(5))).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, got.statusCode());
            assertEquals("shared", got.body());

            PresignedUpload upload = storage.uploadUrl(dir + "direct.png", "image/png", Duration.ofMinutes(5));
            HttpRequest.Builder put = HttpRequest.newBuilder(upload.url()).method(upload.method(),
                HttpRequest.BodyPublishers.ofByteArray(utf8("png!")));
            upload.headers().forEach(put::header);
            assertEquals(200, http.send(put.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals("image/png", storage.stat(dir + "direct.png").orElseThrow().contentType());

            HttpRequest wrongType = HttpRequest.newBuilder(upload.url()).header("Content-Type", "text/html")
                .PUT(HttpRequest.BodyPublishers.ofString("<script>")).build();
            assertEquals(403, http.send(wrongType, HttpResponse.BodyHandlers.discarding()).statusCode(),
                "the signed content type is enforced");
        }
    }

    @Test
    void wrongCredentialsNameTheKeys() {
        Storage wrong = Storage.fromConfig(config("--marlin.storage.files.secret-key=not-the-secret"), "files");
        StorageException e = assertThrows(StorageException.class, () -> wrong.put("x.txt", utf8("x"), "text/plain"));
        assertEquals("S3 refused the credentials of storage 'files' (SignatureDoesNotMatch). Check marlin.storage.files.access-key,"
            + " secret-key and session-token.", e.getMessage());
        assertEquals(Health.Status.DOWN, ((S3Storage) wrong).check().status());
    }

    @Test
    void aMissingBucketSaysSo() {
        Storage missing = Storage.fromConfig(config("--marlin.storage.files.bucket=no-such-bucket-here"), "files");
        StorageException e = assertThrows(StorageException.class, () -> missing.put("x.txt", utf8("x"), "text/plain"));
        assertEquals("Bucket 'no-such-bucket-here' doesn't exist. Create it, or fix marlin.storage.files.bucket.", e.getMessage());
        assertEquals(Health.Status.UP, ((S3Storage) storage).check().status());
        assertEquals(Health.Status.DOWN, ((S3Storage) missing).check().status());
    }

    @Test
    void configNamesWhatIsMissing() {
        Config noBucket = Config.load(Path.of("build/no-config"), new String[] {"--marlin.storage.files.type=s3"}, Map.of(),
            getClass().getClassLoader());
        ConfigException e = assertThrows(ConfigException.class, () -> Storage.fromConfig(noBucket, "files"));
        assertEquals("Storage 'files' is type s3 but has no bucket. Set marlin.storage.files.bucket, such as my-app-files.", e.getMessage());
    }

    @Test
    void awsUsesVirtualHostedUrls() {
        Config aws = Config.load(Path.of("build/no-config"), new String[] {"--marlin.storage.files.type=s3",
            "--marlin.storage.files.bucket=my-files", "--marlin.storage.files.region=eu-west-1",
            "--marlin.storage.files.access-key=AKIA", "--marlin.storage.files.secret-key=secret"}, Map.of(), getClass().getClassLoader());
        String url = Storage.fromConfig(aws, "files").url("a b.txt", Duration.ofMinutes(1)).toString();
        assertTrue(url.startsWith("https://my-files.s3.eu-west-1.amazonaws.com/a%20b.txt?X-Amz-Algorithm="), url);
    }
}
