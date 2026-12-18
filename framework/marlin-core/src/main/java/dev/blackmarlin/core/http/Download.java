package dev.blackmarlin.core.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Objects;

/**
 * A response body sent as a stream, such as a file. Return one from a route, or pass it to
 * {@link Context#download(Download)}.
 *
 * <pre>{@code
 * @Get("/invoices/{id}.pdf")
 * public Download invoice(@Param UUID id) {
 *     return Download.file(invoices.pdf(id)).filename("invoice-" + id + ".pdf");
 * }
 * }</pre>
 *
 * <p>Marlin sends the body without holding it in memory. It answers conditional requests
 * ({@code If-None-Match}, {@code If-Modified-Since}) with 304 when the download has an
 * {@link #etag(String) ETag} or a {@link #lastModified(Instant) modification time}. When the body
 * can be read from an offset, as files can, it answers {@code Range} requests with 206, so
 * players can seek and clients can resume.
 */
public final class Download {

    /**
     * Opens a body from an offset, for downloads that answer {@code Range} requests.
     */
    @FunctionalInterface
    public interface RangeSource {

        /**
         * Opens the body from {@code offset}. The stream may run past {@code length} bytes;
         * Marlin stops reading after them.
         *
         * @param offset the first byte, from 0
         * @param length how many bytes are needed
         * @return the body from offset; Marlin closes it
         * @throws IOException when the body can't be opened
         */
        InputStream open(long offset, long length) throws IOException;
    }

    private String contentType;
    private final long length;
    private final BodyWriter writer;
    private final RangeSource ranges;
    private String filename;
    private boolean inline;
    private String etag;
    private Instant lastModified;
    private String cacheControl;

    private Download(String contentType, long length, BodyWriter writer, RangeSource ranges) {
        this.contentType = contentType == null || contentType.isBlank() ? MediaTypes.OCTET_STREAM : contentType;
        this.length = length;
        this.writer = writer;
        this.ranges = ranges;
    }

    /**
     * A file on disk. Its content type comes from its extension, and it answers {@code Range}
     * and conditional requests: its modification time is the {@code Last-Modified} date and,
     * with its size, its ETag.
     *
     * @param path the file
     * @return the download
     * @throws UncheckedIOException when the file can't be read
     */
    public static Download file(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            long size = Files.size(path);
            Instant modified = Files.getLastModifiedTime(path).toInstant();
            Download download = new Download(MediaTypes.forFilename(path.getFileName().toString()), size, null,
                (offset, count) -> {
                    FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
                    channel.position(offset);
                    return Channels.newInputStream(channel);
                });
            download.lastModified = modified;
            download.etag = "\"" + Long.toHexString(size) + "-" + Long.toHexString(modified.toEpochMilli()) + "\"";
            return download;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path + " for a download", e);
        }
    }

    /**
     * Bytes already in memory. They answer {@code Range} requests too.
     *
     * @param body        the body
     * @param contentType its content type
     * @return the download
     */
    public static Download bytes(byte[] body, String contentType) {
        byte[] copy = body.clone();
        return new Download(contentType, copy.length, null,
            (offset, count) -> new ByteArrayInputStream(copy, (int) offset, (int) Math.min(count, copy.length - offset)));
    }

    /**
     * A body written as it's sent, such as a generated CSV or a zip built on the fly. It can't
     * answer {@code Range} requests.
     *
     * @param contentType its content type
     * @param length      its size in bytes, or {@code -1} when unknown (sent chunked)
     * @param writer      writes the body
     * @return the download
     */
    public static Download stream(String contentType, long length, BodyWriter writer) {
        return new Download(contentType, length, Objects.requireNonNull(writer, "writer"), null);
    }

    /**
     * A body of known size that can be read from any offset, such as an object in storage. It
     * answers {@code Range} requests.
     *
     * @param contentType its content type
     * @param length      its size in bytes
     * @param source      opens it from an offset
     * @return the download
     */
    public static Download ranged(String contentType, long length, RangeSource source) {
        if (length < 0) {
            throw new IllegalArgumentException("A ranged download needs its size; use Download.stream for a body of unknown size.");
        }
        return new Download(contentType, length, null, Objects.requireNonNull(source, "source"));
    }

    /**
     * Saves it as a file named {@code name}: the browser downloads it instead of showing it.
     *
     * @param name the file name the user sees; any characters are allowed
     * @return this download
     */
    public Download filename(String name) {
        this.filename = Objects.requireNonNull(name, "name");
        return this;
    }

    /**
     * Shows it in the browser when it can, such as a PDF or an image, keeping any
     * {@link #filename(String) file name} for when the user saves it.
     *
     * @return this download
     */
    public Download inline() {
        this.inline = true;
        return this;
    }

    /**
     * Replaces the content type.
     *
     * @param contentType the content type, such as {@code image/png}
     * @return this download
     */
    public Download contentType(String contentType) {
        this.contentType = Objects.requireNonNull(contentType, "contentType");
        return this;
    }

    /**
     * Sets the ETag that conditional requests compare. Quotes are added when missing.
     *
     * @param etag an identifier for this version of the body, such as a hash
     * @return this download
     */
    public Download etag(String etag) {
        this.etag = etag == null ? null : etag.startsWith("\"") || etag.startsWith("W/\"") ? etag : "\"" + etag + "\"";
        return this;
    }

    /**
     * Sets the {@code Last-Modified} date that {@code If-Modified-Since} compares.
     *
     * @param lastModified when the body last changed
     * @return this download
     */
    public Download lastModified(Instant lastModified) {
        this.lastModified = lastModified;
        return this;
    }

    /**
     * Sets {@code Cache-Control}, such as {@code public, max-age=31536000, immutable}.
     *
     * @param cacheControl the header value
     * @return this download
     */
    public Download cacheControl(String cacheControl) {
        this.cacheControl = cacheControl;
        return this;
    }

    public String contentType() {
        return contentType;
    }

    /** The size in bytes, or {@code -1} when unknown. */
    public long length() {
        return length;
    }

    /** Whether it can answer {@code Range} requests. */
    public boolean ranged() {
        return ranges != null && length >= 0;
    }

    public String etag() {
        return etag;
    }

    public Instant lastModified() {
        return lastModified;
    }

    public String cacheControl() {
        return cacheControl;
    }

    /** The {@code Content-Disposition} header, or {@code null} for neither a file name nor inline. */
    String disposition() {
        if (filename == null) {
            return inline ? "inline" : null;
        }
        String type = inline ? "inline" : "attachment";
        StringBuilder ascii = new StringBuilder();
        for (char c : filename.toCharArray()) {
            ascii.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
        }
        return type + "; filename=\"" + ascii + "\"; filename*=UTF-8''" + percentEncode(filename);
    }

    /** Writes bytes {@code offset} to {@code offset + count} of the body. */
    BodyWriter slice(long offset, long count) {
        return out -> {
            try (InputStream in = ranges.open(offset, count)) {
                long left = count;
                byte[] buffer = new byte[64 * 1024];
                while (left > 0) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                    if (read < 0) {
                        throw new IOException("The body ended " + left + " bytes early");
                    }
                    out.write(buffer, 0, read);
                    left -= read;
                }
            }
        };
    }

    /** Writes the whole body. */
    BodyWriter whole() {
        return writer != null ? writer : slice(0, length);
    }

    private static String percentEncode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "!#$&+-.^_`|~".indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                    .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }
}
