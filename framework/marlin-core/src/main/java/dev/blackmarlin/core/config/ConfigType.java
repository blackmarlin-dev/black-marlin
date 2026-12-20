package dev.blackmarlin.core.config;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Converts config text to a component's type, for generated {@code @Config} readers.
 *
 * @param expected what a valid value looks like, for error messages
 * @param converter turns the text into the value, throwing when it can't
 * @param <T> the converted type
 */
public record ConfigType<T>(String expected, Converter<T> converter) {

    /** Turns text into a value or throws. */
    @FunctionalInterface
    public interface Converter<T> {
        /**
         * Converts the text.
         *
         * @param text the config value, never blank
         * @return the value
         * @throws Exception when the text isn't valid
         */
        T convert(String text) throws Exception;
    }

    /** Text as written. */
    public static final ConfigType<String> STRING = new ConfigType<>("text", text -> text);
    /** A whole number that fits in an int. */
    public static final ConfigType<Integer> INT = new ConfigType<>("a whole number", text -> Integer.parseInt(text.strip()));
    /** A whole number that fits in a long. */
    public static final ConfigType<Long> LONG = new ConfigType<>("a whole number", text -> Long.parseLong(text.strip()));
    /** A decimal number. */
    public static final ConfigType<Double> DOUBLE = new ConfigType<>("a number", text -> Double.parseDouble(text.strip()));
    /** An exact decimal number. */
    public static final ConfigType<BigDecimal> BIG_DECIMAL = new ConfigType<>("a number", text -> new BigDecimal(text.strip()));
    /** true, false, yes, no, on or off. */
    public static final ConfigType<Boolean> BOOLEAN = new ConfigType<>("true or false", text -> switch (text.strip().toLowerCase(Locale.ROOT)) {
        case "true", "yes", "on" -> true;
        case "false", "no", "off" -> false;
        default -> throw new IllegalArgumentException(text);
    });
    /** 500ms, 10s, 2m, 1h or ISO-8601 such as PT10S. */
    public static final ConfigType<Duration> DURATION = new ConfigType<>("a duration such as 500ms, 10s, 2m or PT10S",
        Config::parseDuration);
    /** A URI; relative ones are allowed. */
    public static final ConfigType<URI> URI_TYPE = new ConfigType<>("a URI such as https://example.com/api", text -> new URI(text.strip()));
    /** A file system path. */
    public static final ConfigType<Path> PATH = new ConfigType<>("a file path", text -> Path.of(text.strip()));
    /** A time of day such as 09:30. */
    public static final ConfigType<LocalTime> LOCAL_TIME = new ConfigType<>("a time of day such as 09:30", text -> LocalTime.parse(text.strip()));
    /** A time zone such as Europe/Paris or UTC. */
    public static final ConfigType<ZoneId> ZONE_ID = new ConfigType<>("a time zone such as Europe/Paris or UTC", text -> ZoneId.of(text.strip()));
    /** A value that's never shown; kept exactly as written. */
    public static final ConfigType<Secret> SECRET = new ConfigType<>("text", Secret::of);

    /**
     * An enum constant, written in any case with {@code -} for {@code _}: {@code read-only} is
     * {@code READ_ONLY}.
     *
     * @param type the enum
     * @param <E>  the enum type
     * @return the converter
     */
    public static <E extends Enum<E>> ConfigType<E> enumOf(Class<E> type) {
        String names = Arrays.stream(type.getEnumConstants()).map(ConfigType::written).collect(Collectors.joining(", "));
        return new ConfigType<>("one of " + names, text -> {
            String wanted = text.strip().replace('-', '_');
            for (E constant : type.getEnumConstants()) {
                if (constant.name().equalsIgnoreCase(wanted)) {
                    return constant;
                }
            }
            throw new IllegalArgumentException(text);
        });
    }

    /**
     * The converter for a class, as {@code @Config} record components use: text, numbers,
     * booleans, durations, URIs, paths, times of day, time zones, secrets and enums.
     *
     * @param type the class, such as {@code Duration.class} or {@code int.class}
     * @param <T>  the type
     * @return the converter
     * @throws IllegalArgumentException for a class config can't convert to, naming the ones it can
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <T> ConfigType<T> of(Class<T> type) {
        Object found = switch (type.getName()) {
            case "java.lang.String" -> STRING;
            case "int", "java.lang.Integer" -> INT;
            case "long", "java.lang.Long" -> LONG;
            case "double", "java.lang.Double" -> DOUBLE;
            case "boolean", "java.lang.Boolean" -> BOOLEAN;
            case "java.math.BigDecimal" -> BIG_DECIMAL;
            case "java.time.Duration" -> DURATION;
            case "java.net.URI" -> URI_TYPE;
            case "java.nio.file.Path" -> PATH;
            case "java.time.LocalTime" -> LOCAL_TIME;
            case "java.time.ZoneId" -> ZONE_ID;
            case "dev.blackmarlin.core.config.Secret" -> SECRET;
            default -> type.isEnum() ? enumOf((Class) type) : null;
        };
        if (found == null) {
            throw new IllegalArgumentException("Config can't convert to " + type.getSimpleName() + ". Use String, int, long, double,"
                + " boolean, BigDecimal, Duration, URI, Path, LocalTime, ZoneId, Secret or an enum, or read a @Config record.");
        }
        return (ConfigType<T>) found;
    }

    /**
     * How an enum constant is written in config: {@code READ_ONLY} is {@code read-only}.
     *
     * @param constant the constant
     * @return the written form
     */
    public static String written(Enum<?> constant) {
        return constant.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
