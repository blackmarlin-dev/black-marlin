package dev.blackmarlin.storage;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;

/** Keys for stored files: checks, and new keys that can't collide. */
public final class Keys {

    private Keys() {
    }

    /**
     * A new key under {@code prefix}: the date, a random id and the extension, such as
     * {@code avatars/2026/12/18/7f3c9a2e-....png}. Use it instead of the user's file name, which
     * can collide and can't be trusted.
     *
     * @param prefix    a folder such as {@code avatars}, or empty
     * @param extension such as {@code png}, with or without the dot, or empty
     * @return the key
     */
    public static String unique(String prefix, String extension) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String ext = extension == null || extension.isBlank() ? "" : "." + extension.replaceFirst("^\\.", "").toLowerCase(Locale.ROOT);
        String folder = prefix == null || prefix.isBlank() ? "" : prefix.replaceAll("^/+|/+$", "") + "/";
        String key = folder + String.format("%d/%02d/%02d/", today.getYear(), today.getMonthValue(), today.getDayOfMonth())
            + UUID.randomUUID() + ext;
        return check(key);
    }

    /**
     * Checks a key: 1 to 1,024 bytes of UTF-8, no leading slash, no {@code .} or {@code ..}
     * segments, no backslashes or control characters.
     *
     * @param key the key
     * @return the key
     * @throws IllegalArgumentException naming what's wrong
     */
    public static String check(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("A storage key can't be empty. Use a path such as avatars/7f3c.png, or Keys.unique(\"avatars\", \"png\").");
        }
        if (key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1024) {
            throw new IllegalArgumentException("Storage key '" + key.substring(0, 40) + "...' is longer than 1,024 bytes. Use a shorter one.");
        }
        if (key.startsWith("/") || key.endsWith("/") || key.contains("//")) {
            throw new IllegalArgumentException("Storage key '" + key + "' has a leading, trailing or doubled slash. Write it like avatars/7f3c.png.");
        }
        if (key.indexOf('\\') >= 0 || key.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw new IllegalArgumentException("Storage key '" + key.replaceAll("\\p{Cntrl}", "?")
                + "' has a backslash or a control character. Use letters, digits and / - _ . only.");
        }
        for (String segment : key.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("Storage key '" + key + "' has a '" + segment + "' segment, which could reach"
                    + " outside the storage. Remove it.");
            }
        }
        return key;
    }
}
