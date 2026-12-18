package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.storage.LocalStorage;
import dev.blackmarlin.storage.MemoryStorage;
import dev.blackmarlin.storage.SignedStorages;
import dev.blackmarlin.storage.Storage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The app serves signed URLs for local and memory storages; StorageFeature is found through ServiceLoader. */
class StorageFeatureTest {

    static final String KEY = "0123456789abcdef0123456789abcdef-test";

    private final List<RunningApp> started = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() {
        started.forEach(RunningApp::stop);
        http.close();
    }

    private RunningApp start(Storage... storages) {
        Config config = Config.load(Path.of("build/no-config"),
            new String[] {"--marlin.server.port=0", "--marlin.server.host=127.0.0.1"}, Map.of(), getClass().getClassLoader());
        MarlinApp app = new MarlinApp(config);
        for (int i = 0; i < storages.length; i++) {
            register(app, i, storages[i]);
        }
        RunningApp running = app.listen();
        started.add(running);
        return running;
    }

    /** Each storage under its own type, as several providers would be. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void register(MarlinApp app, int index, Storage storage) {
        Class type = index == 0 ? Storage.class : storage.getClass();
        app.container().register(type, storage);
    }

    private static MemoryStorage signed(String name, long maxUpload, Clock clock) {
        return SignedStorages.memory(name, KEY, maxUpload, clock);
    }

    private HttpResponse<String> get(RunningApp app, URI url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(app.url() + url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(RunningApp app, URI url, String type, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(app.url() + url)).header("Content-Type", type)
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void signedUrlsDownloadInASandbox() throws Exception {
        MemoryStorage files = signed("files", 1 << 20, Clock.systemUTC());
        RunningApp app = start(files);
        files.put("docs/a b.html", "<script>alert(1)</script>".getBytes(), "text/html");

        URI url = files.url("docs/a b.html", Duration.ofMinutes(5));
        HttpResponse<String> response = get(app, url);

        assertTrue(url.toString().startsWith("/_marlin/storage/files?key=docs/a%20b.html&expires="), url.toString());
        assertEquals(200, response.statusCode());
        assertEquals("<script>alert(1)</script>", response.body());
        assertEquals(SignedStorages.SANDBOX, response.headers().firstValue("Content-Security-Policy").orElseThrow());
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("text/html", response.headers().firstValue("Content-Type").orElseThrow());
    }

    @Test
    void tamperedOrExpiredUrlsAreRefused() throws Exception {
        Instant now = Instant.now();
        MemoryStorage files = signed("files", 1 << 20, Clock.fixed(now, ZoneOffset.UTC));
        MemoryStorage old = signed("files", 1 << 20, Clock.fixed(now.minusSeconds(600), ZoneOffset.UTC));
        RunningApp app = start(files);
        files.put("secret.txt", "s".getBytes(), "text/plain");
        files.put("other.txt", "o".getBytes(), "text/plain");

        String good = files.url("secret.txt", Duration.ofMinutes(5)).toString();
        HttpResponse<String> otherKey = get(app, URI.create(good.replace("key=secret.txt", "key=other.txt")));
        HttpResponse<String> expired = get(app, old.url("secret.txt", Duration.ofMinutes(5)));
        HttpResponse<String> noSignature = get(app, URI.create("/_marlin/storage/files?key=secret.txt"));

        assertEquals(200, get(app, URI.create(good)).statusCode());
        assertEquals(403, otherKey.statusCode());
        assertTrue(otherKey.body().contains("invalid or has expired"), otherKey.body());
        assertEquals(403, expired.statusCode());
        assertEquals(403, noSignature.statusCode());
    }

    @Test
    void signedUploadsStoreOnlyTheSignedTypeAndSize() throws Exception {
        MemoryStorage files = signed("files", 10, Clock.systemUTC());
        RunningApp app = start(files);

        URI upload = files.uploadUrl("in/photo.png", "image/png", Duration.ofMinutes(5)).url();
        HttpResponse<String> stored = put(app, upload, "image/png", "png-bytes");
        HttpResponse<String> wrongType = put(app, upload, "text/html", "<script>");
        HttpResponse<String> tooLarge = put(app, upload, "image/png", "more than ten bytes");
        HttpResponse<String> asDownload = get(app, upload);

        assertEquals(204, stored.statusCode());
        assertTrue(stored.headers().firstValue("ETag").isPresent());
        assertEquals("png-bytes", new String(files.bytes("in/photo.png")));
        assertEquals("image/png", files.stat("in/photo.png").orElseThrow().contentType());
        assertEquals(403, wrongType.statusCode());
        assertEquals(413, tooLarge.statusCode());
        assertTrue(tooLarge.body().contains("marlin.storage.files.max-upload-size"), tooLarge.body());
        assertEquals(403, asDownload.statusCode(), "an upload URL can't download");
    }

    @Test
    void storagesWithoutAKeyServeNothing() throws Exception {
        RunningApp app = start(new MemoryStorage("files"));
        assertEquals(404, get(app, URI.create("/_marlin/storage/files?key=a.txt&expires=1&signature=x")).statusCode());
    }

    @Test
    void twoStoragesCantShareAName() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> start(new MemoryStorage("files"), new LocalStorage("files", Path.of("build/storage-test"))));
        assertTrue(e.getMessage().startsWith("Two storages are named 'files'. Give each its own name"), e.getMessage());
    }
}
