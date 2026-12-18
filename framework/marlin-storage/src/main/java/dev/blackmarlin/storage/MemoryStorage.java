package dev.blackmarlin.storage;

import dev.blackmarlin.aws.SigV4;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Files held in memory, for tests and demos. Everything is lost when the app stops.
 *
 * <pre>{@code
 * Storage files = new MemoryStorage("files");
 * }</pre>
 */
public final class MemoryStorage implements Storage {

    private record Entry(byte[] content, StoredObject object) {
    }

    private final String name;
    private final SignedUrls urls;
    private final Clock clock;
    private final ConcurrentNavigableMap<String, Entry> files = new ConcurrentSkipListMap<>();

    /**
     * An empty storage. It can't sign URLs; configure {@code type: memory} with a
     * {@code signing-key} for that.
     *
     * @param name its name
     */
    public MemoryStorage(String name) {
        this(name, new SignedUrls(name, null, null, 0, Clock.systemUTC()));
    }

    MemoryStorage(String name, SignedUrls urls) {
        this(name, urls, Clock.systemUTC());
    }

    MemoryStorage(String name, SignedUrls urls, Clock clock) {
        this.name = name;
        this.urls = urls;
        this.clock = clock;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public StoredObject put(String key, InputStream content, long length, String contentType) {
        Keys.check(key);
        byte[] bytes;
        try {
            bytes = content.readAllBytes();
        } catch (IOException e) {
            throw new StorageException("Cannot read the content for '" + key + "' in storage '" + name + "'", e);
        }
        Streams.checkLength(name, key, length, bytes.length);
        StoredObject object = new StoredObject(key, bytes.length, Streams.contentType(key, contentType),
            "\"" + SigV4.sha256Hex(bytes).substring(0, 32) + "\"", clock.instant().truncatedTo(ChronoUnit.SECONDS));
        files.put(key, new Entry(bytes, object));
        return object;
    }

    @Override
    public Optional<StoredObject> stat(String key) {
        return Optional.ofNullable(files.get(Keys.check(key))).map(Entry::object);
    }

    @Override
    public InputStream open(String key, long offset, long length) {
        Entry entry = files.get(Keys.check(key));
        if (entry == null) {
            throw new ObjectNotFoundException(name, key);
        }
        int from = (int) Math.min(offset, entry.content().length);
        int count = length < 0 ? entry.content().length - from : (int) Math.min(length, entry.content().length - from);
        return new ByteArrayInputStream(entry.content(), from, count);
    }

    @Override
    public boolean delete(String key) {
        return files.remove(Keys.check(key)) != null;
    }

    @Override
    public List<StoredObject> list(String prefix) {
        String start = prefix == null ? "" : prefix;
        List<StoredObject> out = new ArrayList<>();
        for (Map.Entry<String, Entry> e : files.tailMap(start).entrySet()) {
            if (!e.getKey().startsWith(start)) {
                break;
            }
            out.add(e.getValue().object());
        }
        return out;
    }

    @Override
    public URI url(String key, Duration ttl) {
        return urls.url(key, ttl);
    }

    @Override
    public PresignedUpload uploadUrl(String key, String contentType, Duration ttl) {
        return urls.upload(key, contentType, ttl);
    }

    /** Removes every file. */
    public void clear() {
        files.clear();
    }

    SignedUrls signedUrls() {
        return urls;
    }
}
