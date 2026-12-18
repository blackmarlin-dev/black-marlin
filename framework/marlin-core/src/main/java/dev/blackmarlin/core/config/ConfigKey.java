package dev.blackmarlin.core.config;

/**
 * One key a {@code @Config} record reads, as its generated reader describes it to startup checks,
 * {@code marlin config} and the Dev UI.
 *
 * @param key          the full key, such as {@code payments.gateway-url}
 * @param type         the type as written for people, such as {@code Duration} or {@code fast | slow}
 * @param shape        how the key appears in config: one value, a list, or a map of keys below it
 * @param defaultValue the {@code @Default} text, or null
 * @param required     whether startup fails when nothing sets it
 * @param description  the record's {@code @param} text for the component, or empty
 * @param live         whether the component is {@link Live}, so a reload changes it without a restart
 */
public record ConfigKey(String key, String type, Shape shape, String defaultValue, boolean required, String description,
                        boolean live) {

    /** How a key's values appear in config. */
    public enum Shape {
        /** One value: {@code payments.timeout: 10s}. */
        VALUE,
        /** A list: items {@code key[0]}, {@code key[1]}, or one comma-separated value. */
        LIST,
        /** A map: every key below it, such as {@code payments.headers.X-Request-Id}. */
        MAP
    }

    /**
     * Whether the key is read as a {@link Secret}, alone or in an {@code Optional}, list or map,
     * so its value is masked everywhere.
     *
     * @return true for secret keys
     */
    public boolean secret() {
        return type.equals("Secret") || type.endsWith("<Secret>");
    }

    /**
     * Whether a config key belongs to this one: the key itself, a list item, or an entry of a map.
     *
     * @param candidate a key from the config files
     * @return true when this key reads it
     */
    public boolean covers(String candidate) {
        return switch (shape) {
            case VALUE -> candidate.equals(key);
            case LIST -> candidate.equals(key) || candidate.matches(java.util.regex.Pattern.quote(key) + "\\[\\d+]");
            case MAP -> candidate.startsWith(key + ".");
        };
    }
}
