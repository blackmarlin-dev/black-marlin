package dev.blackmarlin.storage;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.MediaTypes;
import dev.blackmarlin.core.http.Upload;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Files by key, on local disk, an S3-compatible service or in memory, behind one API. Code
 * written against it runs on any of them, so an app can use local disk in development and S3 in
 * production by changing config.
 *
 * <pre>{@code
 * String key = Keys.unique("avatars", upload.extension());
 * storage.put(key, upload);
 * ...
 * @Get("/avatars/{id}")
 * public Download avatar(@Param UUID id) {
 *     return storage.download(users.avatarKey(id));   // 404 when missing; Range and 304 work
 * }
 * }</pre>
 *
 * <p>Build one with {@link #fromConfig(Config, String)}, reading {@code marlin.storage.<name>.*}.
 */
public interface Storage {

    /** The name its settings are under, {@code marlin.storage.<name>}. */
    String name();

    /**
     * Stores content at {@code key}, replacing any file there. Content is streamed, so a large
     * file never sits in memory whole.
     *
     * @param key         where to store it; see {@link Keys#check(String)}
     * @param content     the content; read to the end, not closed
     * @param length      its size in bytes, or {@code -1} when unknown
     * @param contentType its type, such as {@code image/png}
     * @return the stored file
     */
    StoredObject put(String key, InputStream content, long length, String contentType);

    /** Stores bytes at {@code key}. */
    default StoredObject put(String key, byte[] content, String contentType) {
        return put(key, new ByteArrayInputStream(content), content.length, contentType);
    }

    /** Stores a file at {@code key}, with the type its name suggests. */
    default StoredObject put(String key, Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return put(key, in, Files.size(file), MediaTypes.forFilename(file.getFileName().toString()));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file + " to store it", e);
        }
    }

    /** Stores an upload at {@code key}, with the type read from its content. */
    default StoredObject put(String key, Upload upload) {
        try (InputStream in = upload.open()) {
            return put(key, in, upload.size(), upload.contentType());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read upload '" + upload.filename() + "' to store it", e);
        }
    }

    /** The file at {@code key}, or empty when there's none. */
    Optional<StoredObject> stat(String key);

    /** Whether there's a file at {@code key}. */
    default boolean exists(String key) {
        return stat(key).isPresent();
    }

    /**
     * Opens the file at {@code key}.
     *
     * @throws ObjectNotFoundException when there's none
     */
    default InputStream open(String key) {
        return open(key, 0, -1);
    }

    /**
     * Opens part of the file at {@code key}.
     *
     * @param offset the first byte
     * @param length how many bytes, or {@code -1} for the rest
     * @throws ObjectNotFoundException when there's none
     */
    InputStream open(String key, long offset, long length);

    /** The whole file in memory. For large files prefer {@link #open(String)}. */
    default byte[] bytes(String key) {
        try (InputStream in = open(key)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new StorageException("Cannot read '" + key + "' from storage '" + name() + "'", e);
        }
    }

    /**
     * The file at {@code key} as a response: streamed, with its type, ETag and modification
     * time, answering {@code Range} and conditional requests.
     *
     * @throws ObjectNotFoundException when there's none, which answers 404
     */
    default Download download(String key) {
        StoredObject object = stat(key).orElseThrow(() -> new ObjectNotFoundException(name(), key));
        return Download.ranged(object.contentType(), object.size(), (offset, count) -> open(key, offset, count))
            .etag(object.etag()).lastModified(object.lastModified());
    }

    /**
     * Deletes the file at {@code key}.
     *
     * @return whether there was one
     */
    boolean delete(String key);

    /** Every file whose key starts with {@code prefix}, in key order. */
    List<StoredObject> list(String prefix);

    /** Copies the file at {@code from} to {@code to}, replacing what's there. */
    default StoredObject copy(String from, String to) {
        StoredObject source = stat(from).orElseThrow(() -> new ObjectNotFoundException(name(), from));
        try (InputStream in = open(from)) {
            return put(to, in, source.size(), source.contentType());
        } catch (IOException e) {
            throw new StorageException("Cannot copy '" + from + "' to '" + to + "' in storage '" + name() + "'", e);
        }
    }

    /**
     * A URL that downloads the file at {@code key} without signing in, until it expires. Share it
     * with a browser or another service.
     *
     * @param ttl how long it works
     */
    URI url(String key, Duration ttl);

    /**
     * A URL that a browser can {@code PUT} a file to directly, without passing it through the
     * app. Only a file of {@code contentType} is accepted.
     *
     * @param ttl how long it works
     */
    PresignedUpload uploadUrl(String key, String contentType, Duration ttl);

    /**
     * The storage configured under {@code marlin.storage.<name>}: {@code type} is {@code local}
     * (the default), {@code s3} or {@code memory}.
     *
     * @param config the app's config
     * @param name   the storage's name, such as {@code files}
     * @return the storage
     */
    static Storage fromConfig(Config config, String name) {
        String prefix = "marlin.storage." + name + ".";
        String type = config.getString(prefix + "type", "local");
        return switch (type) {
            case "local" -> LocalStorage.fromConfig(config, name);
            case "s3" -> S3Storage.fromConfig(config, name);
            case "memory" -> new MemoryStorage(name, SignedUrls.fromConfig(config, name));
            default -> throw new dev.blackmarlin.core.config.ConfigException("Config key '" + prefix + "type' is '" + type
                + "'. Use local, s3 or memory.");
        };
    }
}
