package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads {@code multipart/form-data} (RFC 7578) as it streams in. Text fields are kept in memory;
 * files stay in memory up to a threshold and go to temporary files beyond it.
 */
final class Multipart {

    /** Limits from {@code marlin.uploads.*}. */
    record Limits(long maxFileSize, long maxFieldSize, int maxParts, int memoryThreshold, Path tempDir) {

        static final String PREFIX = "marlin.uploads.";

        static Limits from(Config config) {
            String dir = config.getString(PREFIX + "temp-dir", "");
            return new Limits(
                config.getSize(PREFIX + "max-file-size", 10L << 20),
                config.getSize(PREFIX + "max-field-size", 1L << 20),
                config.getInt(PREFIX + "max-parts", 100),
                (int) Math.min(Integer.MAX_VALUE, config.getSize(PREFIX + "memory-threshold", 64L << 10)),
                dir.isBlank() ? null : Path.of(dir));
        }
    }

    private static final int HEAD = 512;
    private static final int MAX_HEADER_LINE = 8 * 1024;
    private static final int MAX_HEADERS = 16 * 1024;

    private final Scanner in;
    private final FormSpec spec;
    private final Limits limits;
    private final List<Path> temporary;

    private Multipart(InputStream in, String boundary, FormSpec spec, Limits limits, List<Path> temporary) {
        this.in = new Scanner(in, ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1));
        this.spec = spec;
        this.limits = limits;
        this.temporary = temporary;
    }

    /**
     * Parses the body. Temporary files it creates are added to {@code temporary} for the caller to
     * delete when the request ends.
     */
    static FormData parse(InputStream body, String boundary, FormSpec spec, Limits limits, List<Path> temporary) {
        try {
            return new Multipart(body, boundary, spec, limits, temporary).read();
        } catch (IOException e) {
            throw HttpStatusException.badRequest("The upload couldn't be read: " + e.getMessage());
        }
    }

    /** The boundary from a {@code multipart/form-data} content type. */
    static String boundary(String contentType) {
        for (String param : contentType.split(";")) {
            String p = param.strip();
            if (p.regionMatches(true, 0, "boundary=", 0, 9)) {
                String value = unquote(p.substring(9).strip());
                if (!value.isEmpty() && value.length() <= 70) {
                    return value;
                }
            }
        }
        throw HttpStatusException.badRequest("A multipart/form-data request needs a boundary in its Content-Type."
            + " Let the HTTP client set the header, instead of setting Content-Type by hand.");
    }

    private FormData read() throws IOException {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        Map<String, List<Upload>> files = new LinkedHashMap<>();
        // The body starts with "--boundary"; the scanner looks for "\r\n--boundary", so it's given a
        // leading CRLF. Anything before the first boundary is a preamble and is skipped.
        in.skipPart();
        int parts = 0;
        while (true) {
            int a = in.readRaw();
            int b = in.readRaw();
            if (a == '-' && b == '-') {
                break;
            }
            while (a == ' ' || a == '\t') {
                a = b;
                b = in.readRaw();
            }
            if (a != '\r' || b != '\n') {
                throw new IOException("a boundary line isn't followed by a line break");
            }
            if (++parts > limits.maxParts()) {
                throw new HttpStatusException(413, "The form has more than " + limits.maxParts()
                    + " parts. Send fewer, or raise marlin.uploads.max-parts.");
            }
            Map<String, String> headers = headers();
            String disposition = headers.getOrDefault("content-disposition", "");
            if (!disposition.toLowerCase(Locale.ROOT).startsWith("form-data")) {
                throw new IOException("a part has no Content-Disposition: form-data header");
            }
            Map<String, String> params = params(disposition);
            String name = params.get("name");
            if (name == null) {
                throw new IOException("a part has no field name");
            }
            String filename = params.containsKey("filename*") ? extended(params.get("filename*")) : params.get("filename");
            if (filename == null) {
                fields.computeIfAbsent(name, k -> new ArrayList<>()).add(text(name, charset(headers.get("content-type"))));
                continue;
            }
            FormSpec.FileField rule = spec.field(name);
            if (rule == null) {
                in.skipPart();
                continue;
            }
            List<Upload> list = files.computeIfAbsent(name, k -> new ArrayList<>());
            Upload upload = file(name, filename, headers.getOrDefault("content-type", MediaTypes.OCTET_STREAM), rule);
            if (upload == null) {
                continue;
            }
            if (list.size() >= rule.maxCount()) {
                throw HttpStatusException.badRequest("Field '" + name + "' takes at most " + rule.maxCount()
                    + (rule.maxCount() == 1 ? " file" : " files") + ".");
            }
            list.add(upload);
        }
        files.values().removeIf(List::isEmpty);
        return new FormData(fields, files);
    }

    private Map<String, String> headers() throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        int total = 0;
        while (true) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int c = in.readRaw();
                if (c < 0) {
                    throw new IOException("the body ended inside a part's headers");
                }
                if (previous == '\r' && c == '\n') {
                    break;
                }
                if (previous >= 0) {
                    line.write(previous);
                }
                previous = c;
                if (line.size() > MAX_HEADER_LINE || ++total > MAX_HEADERS) {
                    throw new IOException("a part's headers are too long");
                }
            }
            if (line.size() == 0) {
                return headers;
            }
            String text = line.toString(StandardCharsets.UTF_8);
            int colon = text.indexOf(':');
            if (colon > 0) {
                headers.put(text.substring(0, colon).strip().toLowerCase(Locale.ROOT), text.substring(colon + 1).strip());
            }
        }
    }

    private String text(String name, Charset charset) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer, 0, buffer.length)) >= 0) {
            out.write(buffer, 0, n);
            if (out.size() > limits.maxFieldSize()) {
                throw new HttpStatusException(413, "Form field '" + name + "' is larger than "
                    + Config.formatSize(limits.maxFieldSize()) + ". Send less, or raise marlin.uploads.max-field-size.");
            }
        }
        return out.toString(charset);
    }

    private Upload file(String field, String filename, String claimed, FormSpec.FileField rule) throws IOException {
        long max = rule.maxSize() >= 0 ? rule.maxSize() : limits.maxFileSize();
        byte[] head = new byte[HEAD];
        int headLength = 0;
        ByteArrayOutputStream memory = new ByteArrayOutputStream();
        Path file = null;
        OutputStream disk = null;
        long size = 0;
        byte[] buffer = new byte[64 * 1024];
        try {
            int n;
            while ((n = in.read(buffer, 0, buffer.length)) >= 0) {
                size += n;
                if (size > max) {
                    throw new HttpStatusException(413, "File '" + Upload.safeName(filename) + "' in field '" + field
                        + "' is larger than " + Config.formatSize(max) + ". Send a smaller file, or raise "
                        + (rule.limitName() != null ? "its @MaxSize" : "marlin.uploads.max-file-size") + ".");
                }
                if (headLength < HEAD) {
                    int take = Math.min(HEAD - headLength, n);
                    System.arraycopy(buffer, 0, head, headLength, take);
                    headLength += take;
                }
                if (disk == null && memory.size() + n > limits.memoryThreshold()) {
                    file = limits.tempDir() == null ? Files.createTempFile("marlin-upload-", ".part")
                        : Files.createTempFile(limits.tempDir(), "marlin-upload-", ".part");
                    temporary.add(file);
                    disk = Files.newOutputStream(file);
                    memory.writeTo(disk);
                    memory = null;
                }
                if (disk != null) {
                    disk.write(buffer, 0, n);
                } else {
                    memory.write(buffer, 0, n);
                }
            }
        } finally {
            if (disk != null) {
                disk.close();
            }
        }
        if (size == 0 && filename.isEmpty()) {
            // A file input left empty: browsers send the part with no name and no content.
            return null;
        }
        byte[] first = java.util.Arrays.copyOf(head, headLength);
        String safe = Upload.safeName(filename);
        return new Upload(field, safe, claimed.strip(), MediaTypes.detect(first, safe), size,
            disk == null ? memory.toByteArray() : null, file);
    }

    // ------------------------------------------------------------------ header values

    /** Parameters of a header value such as {@code form-data; name="a"; filename="b.png"}. */
    static Map<String, String> params(String value) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = value.indexOf(';');
        while (i >= 0 && i < value.length()) {
            int eq = value.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = value.substring(i + 1, eq).strip().toLowerCase(Locale.ROOT);
            int j = eq + 1;
            while (j < value.length() && value.charAt(j) == ' ') {
                j++;
            }
            String v;
            if (j < value.length() && value.charAt(j) == '"') {
                StringBuilder quoted = new StringBuilder();
                j++;
                while (j < value.length() && value.charAt(j) != '"') {
                    char c = value.charAt(j);
                    // Browsers escape a quote as %22 and don't use backslashes, so a backslash is
                    // kept unless it escapes a quote: Windows paths keep their separators.
                    if (c == '\\' && j + 1 < value.length() && value.charAt(j + 1) == '"') {
                        c = '"';
                        j++;
                    }
                    quoted.append(c);
                    j++;
                }
                v = quoted.toString();
                i = value.indexOf(';', j);
            } else {
                int end = value.indexOf(';', j);
                v = (end < 0 ? value.substring(j) : value.substring(j, end)).strip();
                i = end;
            }
            out.putIfAbsent(key, v.replace("%22", "\""));
        }
        return out;
    }

    /** An RFC 8187 value such as {@code UTF-8''na%C3%AFve.txt}. */
    private static String extended(String value) {
        int quote = value.indexOf("''");
        if (quote < 0) {
            return value;
        }
        try {
            Charset charset = Charset.forName(value.substring(0, quote));
            return URLDecoder.decode(value.substring(quote + 2).replace("+", "%2B"), charset);
        } catch (IllegalArgumentException e) {
            return value.substring(quote + 2);
        }
    }

    private static Charset charset(String contentType) {
        if (contentType != null) {
            String charset = params("x" + contentType.substring(Math.max(0, contentType.indexOf(';')))).get("charset");
            if (charset != null) {
                try {
                    return Charset.forName(charset);
                } catch (IllegalArgumentException ignored) {
                    // Unknown charsets read as UTF-8.
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String unquote(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value;
    }

    // ------------------------------------------------------------------ reading to a delimiter

    /** Reads a part's bytes up to the next delimiter, which it then consumes. */
    static final class Scanner {

        private final InputStream in;
        private final byte[] delimiter;
        private final byte[] buffer;
        private int pos;
        private int end;
        private boolean eof;
        private boolean atDelimiter;

        Scanner(InputStream in, byte[] delimiter) {
            this.in = in;
            this.delimiter = delimiter;
            this.buffer = new byte[64 * 1024 + delimiter.length];
            // The leading CRLF that lets the first "--boundary" match the delimiter.
            buffer[0] = '\r';
            buffer[1] = '\n';
            end = 2;
        }

        /** The part's next bytes, or -1 once the delimiter is reached. */
        int read(byte[] out, int offset, int length) throws IOException {
            if (atDelimiter) {
                return -1;
            }
            while (true) {
                int found = indexOf();
                if (found >= 0) {
                    int n = Math.min(length, found - pos);
                    if (n > 0) {
                        System.arraycopy(buffer, pos, out, offset, n);
                        pos += n;
                        return n;
                    }
                    pos += delimiter.length;
                    atDelimiter = true;
                    return -1;
                }
                int safe = end - pos - (delimiter.length - 1);
                if (safe > 0) {
                    int n = Math.min(length, safe);
                    System.arraycopy(buffer, pos, out, offset, n);
                    pos += n;
                    return n;
                }
                if (eof) {
                    throw new IOException("the body ended before the closing boundary");
                }
                fill();
            }
        }

        /** Reads past the rest of the part and its delimiter, then starts the next part. */
        void skipPart() throws IOException {
            byte[] scratch = new byte[8192];
            while (read(scratch, 0, scratch.length) >= 0) {
                // discard
            }
            atDelimiter = false;
        }

        /** One byte after a delimiter, without looking for delimiters; -1 at the end. */
        int readRaw() throws IOException {
            atDelimiter = false;
            if (pos == end) {
                if (eof) {
                    return -1;
                }
                fill();
                if (pos == end) {
                    return -1;
                }
            }
            return buffer[pos++] & 0xff;
        }

        private void fill() throws IOException {
            if (pos > 0) {
                System.arraycopy(buffer, pos, buffer, 0, end - pos);
                end -= pos;
                pos = 0;
            }
            int n = in.read(buffer, end, buffer.length - end);
            if (n < 0) {
                eof = true;
            } else {
                end += n;
            }
        }

        private int indexOf() {
            byte first = delimiter[0];
            outer:
            for (int i = pos; i <= end - delimiter.length; i++) {
                if (buffer[i] != first) {
                    continue;
                }
                for (int j = 1; j < delimiter.length; j++) {
                    if (buffer[i + j] != delimiter[j]) {
                        continue outer;
                    }
                }
                return i;
            }
            return -1;
        }
    }
}
