package dev.blackmarlin.core.http;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Decodes a request path once, strictly. Routes match the decoded path and path parameters come
 * from it, so nothing is decoded twice: {@code %252F} is the text {@code %2F}, never a slash.
 *
 * <p>A path is refused (400) when it has a character that must be percent-encoded, a malformed
 * escape, bytes that aren't UTF-8, an encoded NUL, slash or backslash, or a {@code .} or
 * {@code ..} segment. Those are how one path is made to look like another to a proxy, a router
 * or a file system.
 */
final class PathDecoder {

    private PathDecoder() {
    }

    /** Thrown with the reason a path was refused, as the 400's detail. */
    static final class BadPath extends Exception {
        BadPath(String message) {
            super(message, null, false, false);
        }
    }

    /** The decoded, normalized path: no empty segments, {@code /} for the root. */
    static String decode(String raw) throws BadPath {
        if (raw == null || raw.isEmpty()) {
            return "/";
        }
        boolean plain = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new BadPath("The path has a character that must be percent-encoded (" + describe(c) + ").");
            }
            if (c == '%' || c == '\\') {
                plain = false;
            }
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (String segment : raw.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            String decoded = plain ? segment : segment(segment);
            if (decoded.equals(".") || decoded.equals("..")) {
                throw new BadPath("The path has a '" + decoded + "' segment. Send the path it leads to instead.");
            }
            out.append('/').append(decoded);
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    private static String segment(String segment) throws BadPath {
        if (segment.indexOf('\\') >= 0) {
            throw new BadPath("The path has a backslash. Use / between segments.");
        }
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(segment.length());
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c != '%') {
                bytes.write(c);
                continue;
            }
            int high = i + 2 < segment.length() ? Character.digit(segment.charAt(i + 1), 16) : -1;
            int low = high >= 0 ? Character.digit(segment.charAt(i + 2), 16) : -1;
            if (low < 0) {
                throw new BadPath("The path has a malformed escape: '%' must be followed by two hex digits.");
            }
            int b = high << 4 | low;
            if (b == 0 || b == '/' || b == '\\') {
                throw new BadPath("The path has an encoded " + (b == 0 ? "NUL (%00)" : b == '/' ? "slash (%2F)" : "backslash (%5C)")
                    + ", which Marlin refuses so one path can't pass for another.");
            }
            bytes.write(b);
            i += 2;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString();
        } catch (CharacterCodingException e) {
            throw new BadPath("The path's escapes aren't valid UTF-8.");
        }
    }

    private static String describe(char c) {
        return c < 0x20 || c == 0x7F ? String.format("control character 0x%02X", (int) c)
            : c == ' ' ? "a space" : String.format("U+%04X", (int) c);
    }
}
