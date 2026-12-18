package dev.blackmarlin.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.Download;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What every storage does the same way. Each test works under its own prefix. */
abstract class StorageContract {

    abstract Storage storage();

    Storage storage;
    String dir;

    @TempDir
    Path temp;

    @BeforeEach
    void setUp() {
        storage = storage();
        dir = "t-" + UUID.randomUUID() + "/";
    }

    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] random(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    @Test
    void storesAndReadsAFile() {
        StoredObject stored = storage.put(dir + "notes/hello.txt", utf8("hello world"), "text/plain; charset=utf-8");

        assertEquals(dir + "notes/hello.txt", stored.key());
        assertEquals(11, stored.size());
        assertNotNull(stored.etag());
        assertEquals("hello world", new String(storage.bytes(dir + "notes/hello.txt"), StandardCharsets.UTF_8));
        StoredObject stat = storage.stat(dir + "notes/hello.txt").orElseThrow();
        assertEquals(11, stat.size());
        assertEquals("text/plain; charset=utf-8", stat.contentType());
        assertNotNull(stat.lastModified());
        assertTrue(storage.exists(dir + "notes/hello.txt"));
    }

    @Test
    void keepsTheContentTypeEvenWithoutAnExtension() {
        storage.put(dir + "avatar", utf8("<svg/>"), "image/svg+xml");
        assertEquals("image/svg+xml", storage.stat(dir + "avatar").orElseThrow().contentType());
    }

    @Test
    void guessesTheContentTypeFromTheKeyWhenNoneIsGiven() {
        storage.put(dir + "photo.png", random(10), null);
        assertEquals("image/png", storage.stat(dir + "photo.png").orElseThrow().contentType());
    }

    @Test
    void streamsContentOfUnknownLength() throws IOException {
        byte[] content = random(100_000);
        storage.put(dir + "unknown.bin", new ByteArrayInputStream(content), -1, "application/octet-stream");
        try (InputStream in = storage.open(dir + "unknown.bin")) {
            assertArrayEquals(content, in.readAllBytes());
        }
    }

    @Test
    void largeContentOfUnknownLengthGoesUpInParts() {
        byte[] content = random(S3Storage.PART_SIZE * 2 + 1234);
        StoredObject stored = storage.put(dir + "big.bin", new ByteArrayInputStream(content), -1, "application/octet-stream");
        assertEquals(content.length, stored.size());
        assertArrayEquals(content, storage.bytes(dir + "big.bin"));
        assertEquals(content.length, storage.stat(dir + "big.bin").orElseThrow().size());
    }

    @Test
    void aStreamShorterThanItsLengthFails() {
        StorageException e = assertThrows(StorageException.class,
            () -> storage.put(dir + "short.bin", new ByteArrayInputStream(random(10)), 20, "application/octet-stream"));
        assertTrue(e.getMessage().contains("was told '" + dir + "short.bin' has 20 bytes"), e.getMessage());
        assertFalse(storage.exists(dir + "short.bin"));
    }

    @Test
    void storesFilesFromDisk() throws IOException {
        Path file = temp.resolve("report.pdf");
        Files.write(file, utf8("%PDF-1.7"));
        StoredObject stored = storage.put(dir + "report.pdf", file);
        assertEquals("application/pdf", stored.contentType());
        assertEquals(8, storage.stat(dir + "report.pdf").orElseThrow().size());
    }

    @Test
    void opensARange() throws IOException {
        storage.put(dir + "digits.txt", utf8("0123456789"), "text/plain");
        try (InputStream middle = storage.open(dir + "digits.txt", 3, 4);
             InputStream rest = storage.open(dir + "digits.txt", 7, -1)) {
            assertEquals("3456", new String(middle.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("789", new String(rest.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void replacesAFile() {
        storage.put(dir + "a.txt", utf8("first"), "text/plain");
        storage.put(dir + "a.txt", utf8("second!"), "text/plain");
        assertEquals("second!", new String(storage.bytes(dir + "a.txt"), StandardCharsets.UTF_8));
        assertEquals(7, storage.stat(dir + "a.txt").orElseThrow().size());
    }

    @Test
    void storesEmptyFiles() {
        storage.put(dir + "empty.txt", new byte[0], "text/plain");
        assertEquals(0, storage.stat(dir + "empty.txt").orElseThrow().size());
        assertEquals(0, storage.bytes(dir + "empty.txt").length);
    }

    @Test
    void missingFilesAreEmptyOrNotFound() {
        String key = dir + "missing.txt";
        assertTrue(storage.stat(key).isEmpty());
        assertFalse(storage.exists(key));
        ObjectNotFoundException e = assertThrows(ObjectNotFoundException.class, () -> storage.open(key));
        assertEquals(404, e.status());
        assertEquals(key, e.key());
        assertThrows(ObjectNotFoundException.class, () -> storage.download(key));
        assertThrows(ObjectNotFoundException.class, () -> storage.copy(key, dir + "other.txt"));
    }

    @Test
    void deletesAFileOnce() {
        storage.put(dir + "gone/soon.txt", utf8("x"), "text/plain");
        assertTrue(storage.delete(dir + "gone/soon.txt"));
        assertFalse(storage.delete(dir + "gone/soon.txt"));
        assertFalse(storage.exists(dir + "gone/soon.txt"));
    }

    @Test
    void listsByPrefixInKeyOrder() {
        storage.put(dir + "b/2.txt", utf8("22"), "text/plain");
        storage.put(dir + "a/1.txt", utf8("1"), "text/plain");
        storage.put(dir + "b/1.txt", utf8("1"), "text/plain");
        storage.put(dir + "bb.txt", utf8("bb"), "text/plain");

        List<String> all = storage.list(dir).stream().map(StoredObject::key).toList();
        List<StoredObject> b = storage.list(dir + "b/");
        List<String> startingWithB = storage.list(dir + "b").stream().map(StoredObject::key).toList();

        assertEquals(List.of(dir + "a/1.txt", dir + "b/1.txt", dir + "b/2.txt", dir + "bb.txt"), all);
        assertEquals(List.of(dir + "b/1.txt", dir + "b/2.txt"), b.stream().map(StoredObject::key).toList());
        assertEquals(2, b.get(1).size());
        assertEquals(List.of(dir + "b/1.txt", dir + "b/2.txt", dir + "bb.txt"), startingWithB);
        assertEquals(List.of(), storage.list(dir + "nothing/"));
    }

    @Test
    void copiesAFileWithItsType() {
        storage.put(dir + "from", utf8("{\"a\":1}"), "application/json");
        StoredObject copy = storage.copy(dir + "from", dir + "copies/to");
        assertEquals(dir + "copies/to", copy.key());
        assertEquals("application/json", storage.stat(dir + "copies/to").orElseThrow().contentType());
        assertEquals("{\"a\":1}", new String(storage.bytes(dir + "copies/to"), StandardCharsets.UTF_8));
        assertTrue(storage.exists(dir + "from"));
    }

    @Test
    void keysMayHaveSpacesAndAccents() {
        String key = dir + "reports/Q1 résumé (final)+&=.pdf";
        storage.put(key, utf8("pdf"), "application/pdf");
        assertEquals("pdf", new String(storage.bytes(key), StandardCharsets.UTF_8));
        assertEquals(List.of(key), storage.list(dir + "reports/").stream().map(StoredObject::key).toList());
        assertTrue(storage.delete(key));
    }

    @Test
    void refusesKeysThatCouldEscape() {
        for (String key : List.of("../x", "a/../../x", "/etc/passwd", "a//b", "a\\b", "", "a/", "a/./b")) {
            assertThrows(IllegalArgumentException.class, () -> storage.put(key, utf8("x"), "text/plain"), key);
        }
    }

    @Test
    void downloadsAnswerRangesWithTheStoredTypeAndETag() throws IOException {
        StoredObject stored = storage.put(dir + "d.txt", utf8("0123456789"), "text/plain");
        Download download = storage.download(dir + "d.txt");
        assertEquals("text/plain", download.contentType());
        assertEquals(10, download.length());
        assertTrue(download.ranged());
        assertEquals(stored.etag().startsWith("\"") ? stored.etag() : "\"" + stored.etag() + "\"", download.etag());
    }
}
