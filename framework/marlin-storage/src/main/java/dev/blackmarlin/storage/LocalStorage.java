package dev.blackmarlin.storage;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.http.MediaTypes;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Files in a folder on local disk, one file per key: {@code avatars/7f3c.png} is
 * {@code <root>/avatars/7f3c.png}. Writes go to a temporary file first and are moved into place,
 * so a reader never sees half a file. The content type is kept in an extended attribute where the
 * file system has them, and otherwise comes from the key's extension.
 *
 * <p>Settings, under {@code marlin.storage.<name>}: {@code root} (default {@code storage/<name>}),
 * and for signed URLs {@code signing-key}, {@code base-url} and {@code max-upload-size}.
 */
public final class LocalStorage implements Storage, HealthCheck {

    private static final String TYPE_ATTRIBUTE = "marlin.content-type";
    private static final String TEMP_PREFIX = ".marlin-";
    private static final String TEMP_SUFFIX = ".tmp";

    private final String name;
    private final Path root;
    private final SignedUrls urls;

    /**
     * A storage in {@code root}, which is created when missing. It can't sign URLs.
     *
     * @param name its name
     * @param root its folder
     */
    public LocalStorage(String name, Path root) {
        this(name, root, new SignedUrls(name, null, null, 0, java.time.Clock.systemUTC()));
    }

    LocalStorage(String name, Path root, SignedUrls urls) {
        this.name = name;
        this.root = root.toAbsolutePath().normalize();
        this.urls = urls;
    }

    /** The storage configured under {@code marlin.storage.<name>}. */
    public static LocalStorage fromConfig(Config config, String name) {
        Path root = Path.of(config.getString("marlin.storage." + name + ".root", "storage/" + name));
        return new LocalStorage(name, root, SignedUrls.fromConfig(config, name));
    }

    @Override
    public String name() {
        return name;
    }

    /** The folder files are kept in. */
    public Path root() {
        return root;
    }

    /** The file that holds {@code key}, whether or not it exists. */
    public Path path(String key) {
        Path path = root.resolve(Keys.check(key)).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IllegalArgumentException("Storage key '" + key + "' points outside " + root + ". Use a relative path such as avatars/7f3c.png.");
        }
        return path;
    }

    @Override
    public StoredObject put(String key, InputStream content, long length, String contentType) {
        Path target = path(key);
        String type = Streams.contentType(key, contentType);
        Path temp = null;
        try {
            Files.createDirectories(target.getParent());
            temp = target.resolveSibling(TEMP_PREFIX + UUID.randomUUID() + TEMP_SUFFIX);
            long written;
            try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                written = content.transferTo(out);
            }
            Streams.checkLength(name, key, length, written);
            writeType(temp, type, target);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            return describe(key, target, Files.readAttributes(target, BasicFileAttributes.class));
        } catch (IOException e) {
            throw new StorageException("Cannot write '" + key + "' to " + root + " for storage '" + name + "': " + e.getMessage()
                + ". Check the folder exists and the app can write to it, or set marlin.storage." + name + ".root.", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // Best effort: a leftover temporary file is skipped by list().
                }
            }
        }
    }

    @Override
    public Optional<StoredObject> stat(String key) {
        Path path = path(key);
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            return attributes.isRegularFile() ? Optional.of(describe(key, path, attributes)) : Optional.empty();
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new StorageException("Cannot read '" + key + "' in storage '" + name + "': " + e.getMessage(), e);
        }
    }

    @Override
    public InputStream open(String key, long offset, long length) {
        Path path = path(key);
        try {
            FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
            if (offset > 0) {
                channel.position(offset);
            }
            return Streams.bounded(Channels.newInputStream(channel), length);
        } catch (NoSuchFileException e) {
            throw new ObjectNotFoundException(name, key);
        } catch (IOException e) {
            if (Files.isDirectory(path)) {
                throw new ObjectNotFoundException(name, key);
            }
            throw new StorageException("Cannot read '" + key + "' in storage '" + name + "': " + e.getMessage(), e);
        }
    }

    @Override
    public boolean delete(String key) {
        Path path = path(key);
        try {
            if (Files.isDirectory(path) || !Files.deleteIfExists(path)) {
                return false;
            }
            for (Path folder = path.getParent(); folder != null && !folder.equals(root) && folder.startsWith(root);
                 folder = folder.getParent()) {
                try {
                    Files.delete(folder);
                } catch (DirectoryNotEmptyException | NoSuchFileException e) {
                    break;
                }
            }
            return true;
        } catch (IOException e) {
            throw new StorageException("Cannot delete '" + key + "' in storage '" + name + "': " + e.getMessage(), e);
        }
    }

    @Override
    public List<StoredObject> list(String prefix) {
        String start = prefix == null ? "" : prefix;
        if (start.indexOf('\\') >= 0 || start.startsWith("/") || ("/" + start + "/").contains("/../")) {
            throw new IllegalArgumentException("List prefix '" + start + "' must be a relative key prefix such as avatars/.");
        }
        Path folder = root.resolve(start.contains("/") ? start.substring(0, start.lastIndexOf('/')) : "").normalize();
        if (!folder.startsWith(root) || !Files.isDirectory(folder)) {
            return List.of();
        }
        List<StoredObject> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(folder)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                String file = path.getFileName().toString();
                if (file.startsWith(TEMP_PREFIX) && file.endsWith(TEMP_SUFFIX)) {
                    continue;
                }
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(path, BasicFileAttributes.class);
                } catch (NoSuchFileException e) {
                    continue;
                }
                if (!attributes.isRegularFile()) {
                    continue;
                }
                String key = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                if (key.startsWith(start)) {
                    out.add(describe(key, path, attributes));
                }
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            throw new StorageException("Cannot list '" + start + "' in storage '" + name + "': " + e.getMessage(), e);
        }
        out.sort(Comparator.comparing(StoredObject::key));
        return out;
    }

    @Override
    public StoredObject copy(String from, String to) {
        Path source = path(from);
        if (!Files.isRegularFile(source)) {
            throw new ObjectNotFoundException(name, from);
        }
        try (InputStream in = Files.newInputStream(source)) {
            return put(to, in, Files.size(source), readType(source));
        } catch (NoSuchFileException e) {
            throw new ObjectNotFoundException(name, from);
        } catch (IOException e) {
            throw new StorageException("Cannot copy '" + from + "' to '" + to + "' in storage '" + name + "': " + e.getMessage(), e);
        }
    }

    @Override
    public URI url(String key, Duration ttl) {
        return urls.url(key, ttl);
    }

    @Override
    public PresignedUpload uploadUrl(String key, String contentType, Duration ttl) {
        return urls.upload(key, contentType, ttl);
    }

    /** Signs and checks this storage's URLs; {@code StorageFeature} serves them. */
    SignedUrls signedUrls() {
        return urls;
    }

    @Override
    public Health check() throws IOException {
        Files.createDirectories(root);
        if (!Files.isWritable(root)) {
            return Health.down("The app can't write to " + root + ". Fix its permissions or set marlin.storage." + name + ".root.");
        }
        return Health.up();
    }

    private StoredObject describe(String key, Path path, BasicFileAttributes attributes) {
        long modified = attributes.lastModifiedTime().toMillis();
        return new StoredObject(key, attributes.size(), readType(path),
            "\"" + Long.toHexString(attributes.size()) + "-" + Long.toHexString(modified) + "\"",
            attributes.lastModifiedTime().toInstant());
    }

    /** Keeps the type with the file, unless the target's extension already says it. */
    private static void writeType(Path path, String type, Path target) {
        UserDefinedFileAttributeView view = Files.getFileAttributeView(path, UserDefinedFileAttributeView.class);
        if (view == null || type.equals(MediaTypes.forFilename(target.getFileName().toString()))) {
            return;
        }
        try {
            view.write(TYPE_ATTRIBUTE, StandardCharsets.UTF_8.encode(type));
        } catch (IOException | UnsupportedOperationException e) {
            // The file system has no extended attributes: the type comes from the extension.
        }
    }

    private static String readType(Path path) {
        UserDefinedFileAttributeView view = Files.getFileAttributeView(path, UserDefinedFileAttributeView.class);
        if (view != null) {
            try {
                if (view.list().contains(TYPE_ATTRIBUTE)) {
                    ByteBuffer buffer = ByteBuffer.allocate(view.size(TYPE_ATTRIBUTE));
                    view.read(TYPE_ATTRIBUTE, buffer);
                    return StandardCharsets.UTF_8.decode(buffer.flip()).toString();
                }
            } catch (IOException | UnsupportedOperationException e) {
                // Fall back to the extension.
            }
        }
        return MediaTypes.forFilename(path.getFileName().toString());
    }
}
