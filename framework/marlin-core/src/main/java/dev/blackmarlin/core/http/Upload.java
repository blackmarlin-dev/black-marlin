package dev.blackmarlin.core.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * A file from a multipart form. Small files are held in memory; larger ones in a temporary file
 * that's deleted when the request ends. Keep a file by moving it with {@link #transferTo(Path)}
 * or by putting it in storage while the request runs.
 */
public final class Upload {

    private final String field;
    private final String filename;
    private final String claimedType;
    private final String contentType;
    private final long size;
    private final byte[] memory;
    private Path file;

    Upload(String field, String filename, String claimedType, String contentType, long size, byte[] memory, Path file) {
        this.field = field;
        this.filename = filename;
        this.claimedType = claimedType;
        this.contentType = contentType;
        this.size = size;
        this.memory = memory;
        this.file = file;
    }

    /**
     * A file made in code, for tests and for passing data on as an upload.
     *
     * @param filename    its name
     * @param contentType its type
     * @param bytes       its content
     * @return the upload
     */
    public static Upload of(String filename, String contentType, byte[] bytes) {
        return new Upload("file", safeName(filename), contentType, contentType, bytes.length, bytes.clone(), null);
    }

    /** The form field it came in. */
    public String field() {
        return field;
    }

    /**
     * The file's name as the user's device had it, made safe: no folders, control characters or
     * leading dots, and at most 255 characters. Never use it as a path without your own prefix;
     * prefer a generated key for storage.
     */
    public String filename() {
        return filename;
    }

    /** The extension in lower case without the dot, such as {@code png}, or an empty string. */
    public String extension() {
        int dot = filename.lastIndexOf('.');
        return dot <= 0 ? "" : filename.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * The type read from the file's first bytes, or from its extension for formats without a
     * signature, such as CSV. This is what {@code @ContentType} checks.
     */
    public String contentType() {
        return contentType;
    }

    /** The type the client sent with the file. Don't trust it; use {@link #contentType()}. */
    public String claimedContentType() {
        return claimedType;
    }

    /** The size in bytes. */
    public long size() {
        return size;
    }

    /**
     * Opens the content. Each call starts from the beginning.
     *
     * @return the content; close it when done
     */
    public InputStream open() {
        try {
            return memory != null ? new ByteArrayInputStream(memory) : Files.newInputStream(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read upload '" + filename + "'. Read it before the request ends.", e);
        }
    }

    /** The whole content in memory. For large files prefer {@link #open()} or {@link #transferTo(Path)}. */
    public byte[] bytes() {
        if (memory != null) {
            return memory.clone();
        }
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read upload '" + filename + "'. Read it before the request ends.", e);
        }
    }

    /** The content as UTF-8 text. */
    public String text() {
        return new String(bytes(), StandardCharsets.UTF_8);
    }

    /**
     * Saves the file at {@code target}, replacing what's there. A file already on disk is moved
     * rather than copied when it can be.
     *
     * @param target where to save it; its folder must exist
     * @return {@code target}
     */
    public Path transferTo(Path target) {
        try {
            if (memory != null) {
                Files.write(target, memory);
            } else {
                try {
                    Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
                    // The temporary file is gone; reading this upload again reads the target.
                    file = target;
                    return target;
                } catch (IOException | UnsupportedOperationException e) {
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot save upload '" + filename + "' to " + target, e);
        }
    }

    @Override
    public String toString() {
        return "Upload[" + field + ": " + filename + ", " + contentType + ", " + size + " bytes]";
    }

    /** Strips folders, control characters and leading dots from a client's file name. */
    static String safeName(String name) {
        if (name == null) {
            return "";
        }
        String base = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        StringBuilder out = new StringBuilder();
        base.codePoints().filter(c -> c >= 0x20 && c != 0x7f && !Character.isISOControl(c)).forEach(out::appendCodePoint);
        String cleaned = out.toString().strip();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.length() > 255) {
            int dot = cleaned.lastIndexOf('.');
            String extension = dot > 0 && cleaned.length() - dot <= 16 ? cleaned.substring(dot) : "";
            cleaned = cleaned.substring(0, 255 - extension.length()) + extension;
        }
        return cleaned;
    }
}
