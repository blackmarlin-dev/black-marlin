package dev.blackmarlin.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.health.Health;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The contract on disk, and what only local storage does. */
class LocalStorageTest extends StorageContract {

    @Override
    Storage storage() {
        return new LocalStorage("local", temp.resolve("root"));
    }

    static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), LocalStorageTest.class.getClassLoader());
    }

    @Test
    void keepsEachFileAtItsKey() throws Exception {
        storage.put(dir + "avatars/7f3c.png", utf8("png"), "image/png");
        Path file = temp.resolve("root").resolve(dir + "avatars/7f3c.png");
        assertEquals("png", Files.readString(file));
        assertEquals(file, ((LocalStorage) storage).path(dir + "avatars/7f3c.png"));
    }

    @Test
    void deletingTheLastFileRemovesItsEmptyFolders() {
        storage.put(dir + "a/b/c.txt", utf8("c"), "text/plain");
        storage.put(dir + "a/keep.txt", utf8("k"), "text/plain");
        storage.delete(dir + "a/b/c.txt");
        assertFalse(Files.exists(temp.resolve("root").resolve(dir + "a/b")));
        assertTrue(Files.exists(temp.resolve("root").resolve(dir + "a")));
        assertTrue(Files.isDirectory(temp.resolve("root")), "the root stays");
    }

    @Test
    void listingSkipsUnfinishedWritesAndFolders() throws Exception {
        storage.put(dir + "done.txt", utf8("d"), "text/plain");
        Path folder = temp.resolve("root").resolve(dir);
        Files.writeString(folder.resolve(".marlin-123.tmp"), "half");
        Files.createDirectories(folder.resolve("empty"));
        assertEquals(List.of(dir + "done.txt"), storage.list(dir).stream().map(StoredObject::key).toList());
        assertTrue(storage.stat(dir + "empty").isEmpty(), "a folder isn't a file");
    }

    @Test
    void listPrefixesCantEscapeTheRoot() {
        assertThrows(IllegalArgumentException.class, () -> storage.list("../"));
        assertThrows(IllegalArgumentException.class, () -> storage.list("/etc"));
    }

    @Test
    void isConfiguredByName() {
        Storage files = Storage.fromConfig(config("--marlin.storage.files.root=" + temp.resolve("files")), "files");
        Storage defaults = Storage.fromConfig(config(), "uploads");

        assertTrue(files instanceof LocalStorage);
        assertEquals("files", files.name());
        assertEquals(temp.resolve("files").toAbsolutePath(), ((LocalStorage) files).root());
        assertEquals(Path.of("storage/uploads").toAbsolutePath(), ((LocalStorage) defaults).root());
    }

    @Test
    void anUnknownTypeNamesTheChoices() {
        ConfigException e = assertThrows(ConfigException.class,
            () -> Storage.fromConfig(config("--marlin.storage.files.type=gcs"), "files"));
        assertEquals("Config key 'marlin.storage.files.type' is 'gcs'. Use local, s3 or memory.", e.getMessage());
    }

    @Test
    void signedUrlsNeedAKey() {
        StorageException e = assertThrows(StorageException.class, () -> storage.url("a.txt", java.time.Duration.ofMinutes(1)));
        assertTrue(e.getMessage().contains("Set marlin.storage.local.signing-key"), e.getMessage());
        ConfigException shortKey = assertThrows(ConfigException.class,
            () -> Storage.fromConfig(config("--marlin.storage.files.signing-key=too-short"), "files"));
        assertTrue(shortKey.getMessage().contains("at least 32 random characters"), shortKey.getMessage());
    }

    @Test
    void isHealthyWhenItCanWrite() throws Exception {
        assertEquals(Health.Status.UP, ((LocalStorage) storage).check().status());
    }
}
