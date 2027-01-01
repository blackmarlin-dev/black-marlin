package dev.blackmarlin.core.json;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.RequestScope;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;

/**
 * Writes {@link Mask @Mask} values: masked in {@link Json#writeOutgoing}, as they are everywhere
 * else. Jackson creates it through the annotation; apps don't use it.
 */
public final class MaskSerializer extends ValueSerializer<Object> {

    static final String STARS = "******";

    private final Mask mask;

    /** For Jackson, before it knows the property. */
    public MaskSerializer() {
        this(null);
    }

    private MaskSerializer(Mask mask) {
        this.mask = mask;
    }

    @Override
    public ValueSerializer<?> createContextual(SerializationContext context, BeanProperty property) {
        Mask found = property == null ? null : property.getAnnotation(Mask.class);
        return found == null ? this : new MaskSerializer(found);
    }

    @Override
    public void serialize(Object value, JsonGenerator out, SerializationContext context) throws JacksonException {
        if (mask == null || !Json.outgoing(context) || shown(mask)) {
            context.findValueSerializer(value.getClass()).serialize(value, out, context);
            return;
        }
        out.writeString(mask(String.valueOf(value), mask));
    }

    private static boolean shown(Mask mask) {
        return !mask.unless().isEmpty() && RequestScope.find().flatMap(Principal::current)
            .map(p -> p.hasPermission(mask.unless())).orElse(false);
    }

    static String mask(String value, Mask mask) {
        return mask(value, mask.style(), mask.keepFirst(), mask.keepLast());
    }

    /**
     * {@code value} as {@code @Mask(style = style, keepFirst = ..., keepLast = ...)} shows it, for
     * code that writes values out itself, such as the admin screens (ADR 0098).
     */
    public static String mask(String value, Mask.Style style, int keepFirst, int keepLast) {
        return switch (style) {
            case FULL -> keep(value, keepFirst, keepLast);
            case EMAIL -> {
                int at = value.lastIndexOf('@');
                yield at <= 0 ? STARS : value.charAt(0) + STARS + value.substring(at);
            }
            case PHONE -> {
                String digits = value.replaceAll("[^0-9]", "");
                yield digits.length() < 6 ? STARS
                    : (value.strip().startsWith("+") ? "+" + digits.substring(0, 2) : "") + STARS + digits.substring(digits.length() - 2);
            }
        };
    }

    /** Shows the ends only when at least as much stays hidden, so short values are masked whole. */
    private static String keep(String value, int first, int last) {
        int shown = Math.max(first, 0) + Math.max(last, 0);
        if (shown == 0 || value.length() < shown * 2) {
            return STARS;
        }
        return value.substring(0, Math.max(first, 0)) + STARS + value.substring(value.length() - Math.max(last, 0));
    }
}
