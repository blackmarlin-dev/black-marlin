package dev.blackmarlin.core.http;

import java.util.Locale;
import java.util.Map;

/** Content types for file names, for downloads and stored files. */
public final class MediaTypes {

    public static final String OCTET_STREAM = "application/octet-stream";

    private static final Map<String, String> BY_EXTENSION = Map.ofEntries(
        Map.entry("txt", "text/plain; charset=utf-8"),
        Map.entry("html", "text/html; charset=utf-8"),
        Map.entry("htm", "text/html; charset=utf-8"),
        Map.entry("css", "text/css; charset=utf-8"),
        Map.entry("csv", "text/csv; charset=utf-8"),
        Map.entry("md", "text/markdown; charset=utf-8"),
        Map.entry("js", "text/javascript; charset=utf-8"),
        Map.entry("mjs", "text/javascript; charset=utf-8"),
        Map.entry("json", "application/json"),
        Map.entry("xml", "application/xml"),
        Map.entry("pdf", "application/pdf"),
        Map.entry("zip", "application/zip"),
        Map.entry("gz", "application/gzip"),
        Map.entry("tar", "application/x-tar"),
        Map.entry("wasm", "application/wasm"),
        Map.entry("doc", "application/msword"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("xls", "application/vnd.ms-excel"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
        Map.entry("png", "image/png"),
        Map.entry("jpg", "image/jpeg"),
        Map.entry("jpeg", "image/jpeg"),
        Map.entry("gif", "image/gif"),
        Map.entry("webp", "image/webp"),
        Map.entry("avif", "image/avif"),
        Map.entry("heic", "image/heic"),
        Map.entry("svg", "image/svg+xml"),
        Map.entry("ico", "image/x-icon"),
        Map.entry("bmp", "image/bmp"),
        Map.entry("tif", "image/tiff"),
        Map.entry("tiff", "image/tiff"),
        Map.entry("mp3", "audio/mpeg"),
        Map.entry("wav", "audio/wav"),
        Map.entry("ogg", "audio/ogg"),
        Map.entry("m4a", "audio/mp4"),
        Map.entry("mp4", "video/mp4"),
        Map.entry("webm", "video/webm"),
        Map.entry("mov", "video/quicktime"),
        Map.entry("woff", "font/woff"),
        Map.entry("woff2", "font/woff2"),
        Map.entry("ttf", "font/ttf"),
        Map.entry("otf", "font/otf"));

    private MediaTypes() {
    }

    /**
     * The content type for a file name, from its extension.
     *
     * @param filename a file name or path, such as {@code report.pdf}
     * @return the content type, or {@code application/octet-stream} for an unknown extension
     */
    public static String forFilename(String filename) {
        if (filename == null) {
            return OCTET_STREAM;
        }
        String name = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? OCTET_STREAM : BY_EXTENSION.getOrDefault(name.substring(dot + 1).toLowerCase(Locale.ROOT), OCTET_STREAM);
    }

    /**
     * The media type without parameters, in lower case: {@code text/plain; charset=utf-8} gives
     * {@code text/plain}.
     *
     * @param contentType a content type, or {@code null}
     * @return the bare media type, or an empty string
     */
    public static String essence(String contentType) {
        return contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }

    /**
     * The type of a file from its first bytes, falling back to its name for formats without a
     * signature. A file that starts like HTML is {@code text/html} whatever its name, so it can't
     * pass as an image.
     *
     * @param head     the first bytes, up to 512
     * @param filename the file's name, for formats without a signature
     * @return the detected type
     */
    public static String detect(byte[] head, String filename) {
        String signed = signature(head);
        if (signed != null) {
            String byName = forFilename(filename);
            // Office documents, JARs and EPUBs are zip files: trust the name only for zip kinds.
            if (signed.equals("application/zip") && byName.startsWith("application/vnd.openxmlformats")) {
                return byName;
            }
            return signed;
        }
        if (looksLikeText(head)) {
            String text = new String(head, java.nio.charset.StandardCharsets.ISO_8859_1).stripLeading().toLowerCase(Locale.ROOT);
            if (text.startsWith("<!doctype html") || text.startsWith("<html") || text.startsWith("<head")
                || text.startsWith("<body") || text.startsWith("<script") || text.startsWith("<iframe")) {
                return "text/html; charset=utf-8";
            }
            if (text.startsWith("<svg") || (text.startsWith("<?xml") && text.contains("<svg"))) {
                return "image/svg+xml";
            }
            String byName = forFilename(filename);
            return byName.startsWith("text/") || byName.equals("application/json") || byName.equals("application/xml")
                ? byName : "text/plain; charset=utf-8";
        }
        return OCTET_STREAM;
    }

    /**
     * Whether a type matches a pattern such as {@code image/png} or {@code image/*}, ignoring
     * parameters and case.
     *
     * @param contentType the type to test
     * @param pattern     {@code type/subtype}, {@code type/*} or {@code *}{@code /*}
     * @return whether it matches
     */
    public static boolean matches(String contentType, String pattern) {
        String type = essence(contentType);
        String p = essence(pattern);
        if (p.equals("*/*")) {
            return true;
        }
        if (p.endsWith("/*")) {
            return type.startsWith(p.substring(0, p.length() - 1));
        }
        return type.equals(p);
    }

    private static String signature(byte[] h) {
        if (starts(h, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return "image/png";
        }
        if (starts(h, 0xFF, 0xD8, 0xFF)) {
            return "image/jpeg";
        }
        if (starts(h, 'G', 'I', 'F', '8')) {
            return "image/gif";
        }
        if (starts(h, 'R', 'I', 'F', 'F') && at(h, 8, 'W', 'E', 'B', 'P')) {
            return "image/webp";
        }
        if (starts(h, 'R', 'I', 'F', 'F') && at(h, 8, 'W', 'A', 'V', 'E')) {
            return "audio/wav";
        }
        if (starts(h, 'B', 'M')) {
            return h.length > 14 ? "image/bmp" : null;
        }
        if (starts(h, 'I', 'I', 0x2A, 0x00) || starts(h, 'M', 'M', 0x00, 0x2A)) {
            return "image/tiff";
        }
        if (starts(h, 0x00, 0x00, 0x01, 0x00)) {
            return "image/x-icon";
        }
        if (at(h, 4, 'f', 't', 'y', 'p')) {
            String brand = h.length >= 12 ? new String(h, 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1) : "";
            return switch (brand) {
                case "avif", "avis" -> "image/avif";
                case "heic", "heix", "heim", "heis", "mif1", "msf1" -> "image/heic";
                case "qt  " -> "video/quicktime";
                case "M4A " -> "audio/mp4";
                default -> "video/mp4";
            };
        }
        if (starts(h, 0x1A, 0x45, 0xDF, 0xA3)) {
            return "video/webm";
        }
        if (starts(h, 'O', 'g', 'g', 'S')) {
            return "audio/ogg";
        }
        if (starts(h, 'I', 'D', '3') || starts(h, 0xFF, 0xFB) || starts(h, 0xFF, 0xF3) || starts(h, 0xFF, 0xF2)) {
            return "audio/mpeg";
        }
        if (starts(h, '%', 'P', 'D', 'F', '-')) {
            return "application/pdf";
        }
        if (starts(h, 'P', 'K', 0x03, 0x04) || starts(h, 'P', 'K', 0x05, 0x06)) {
            return "application/zip";
        }
        if (starts(h, 0x1F, 0x8B)) {
            return "application/gzip";
        }
        if (starts(h, 0x00, 'a', 's', 'm')) {
            return "application/wasm";
        }
        if (starts(h, 'w', 'O', 'F', '2')) {
            return "font/woff2";
        }
        if (starts(h, 'w', 'O', 'F', 'F')) {
            return "font/woff";
        }
        if (starts(h, 0x7F, 'E', 'L', 'F') || starts(h, 'M', 'Z') || starts(h, 0xCF, 0xFA, 0xED, 0xFE)
            || starts(h, 0xCA, 0xFE, 0xBA, 0xBE)) {
            return "application/x-executable";
        }
        return null;
    }

    private static boolean looksLikeText(byte[] head) {
        if (head.length == 0) {
            return false;
        }
        int start = starts(head, 0xEF, 0xBB, 0xBF) ? 3 : 0;
        for (int i = start; i < head.length; i++) {
            int b = head[i] & 0xff;
            if (b == 0 || (b < 0x20 && b != '\t' && b != '\n' && b != '\r' && b != 0x0C && b != 0x1B)) {
                return false;
            }
        }
        return true;
    }

    private static boolean starts(byte[] h, int... bytes) {
        return at(h, 0, bytes);
    }

    private static boolean at(byte[] h, int offset, int... bytes) {
        if (h.length < offset + bytes.length) {
            return false;
        }
        for (int i = 0; i < bytes.length; i++) {
            if ((h[offset + i] & 0xff) != bytes[i]) {
                return false;
            }
        }
        return true;
    }
}
