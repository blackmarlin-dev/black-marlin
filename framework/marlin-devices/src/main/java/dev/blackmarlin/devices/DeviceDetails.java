package dev.blackmarlin.devices;

import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * What the client declares about its device, from the {@code X-Marlin-Device} header: base64url
 * JSON, which the generated TypeScript client sends once per session and when it changes. Every
 * field is declared, so business rules shouldn't treat it as proof. Unknown fields are null.
 *
 * <pre>{@code
 * {"platform":"web","browser":"Chrome","os":"macOS","osVersion":"15.2","timezone":"Africa/Lagos","language":"en-NG","screen":"1512x982"}
 * }</pre>
 */
public record DeviceDetails(String platform, String browser, String os, String osVersion, String appVersion, String model,
                            String manufacturer, String screen, String timezone, String language, Boolean biometrics,
                            Boolean emulator, Boolean rooted) {

    /** The header the details come in. */
    public static final String HEADER = "X-Marlin-Device";
    /** Nothing declared. */
    public static final DeviceDetails NONE = new DeviceDetails(null, null, null, null, null, null, null, null, null, null, null,
        null, null);
    // Larger headers are ignored rather than parsed.
    private static final int MAX_HEADER = 2048;

    /** The details in a header value, or {@link #NONE} when it's missing or isn't base64url JSON. */
    public static DeviceDetails parse(String header) {
        if (header == null || header.isBlank() || header.length() > MAX_HEADER) {
            return NONE;
        }
        Object parsed;
        try {
            parsed = Json.parse(new String(Base64.getUrlDecoder().decode(header.strip()), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return NONE;
        }
        if (!(parsed instanceof Map<?, ?> m)) {
            return NONE;
        }
        return new DeviceDetails(text(m, "platform", 40), text(m, "browser", 80), text(m, "os", 80), text(m, "osVersion", 80),
            text(m, "appVersion", 80), text(m, "model", 120), text(m, "manufacturer", 120), text(m, "screen", 40),
            text(m, "timezone", 80), text(m, "language", 40), flag(m, "biometrics"), flag(m, "emulator"), flag(m, "rooted"));
    }

    /** Whether anything is declared. */
    public boolean any() {
        return !equals(NONE);
    }

    /** A name for the device, such as {@code Chrome on macOS} or {@code Pixel 8}. */
    public String name() {
        if (model != null) {
            return cap(manufacturer != null && !model.startsWith(manufacturer) ? manufacturer + " " + model : model);
        }
        if (browser != null && os != null) {
            return cap(browser + " on " + os);
        }
        String one = browser != null ? browser : os != null ? os : platform;
        return one == null ? "Unknown device" : cap(one);
    }

    /** These details, with fields this one lacks taken from {@code older}. */
    public DeviceDetails over(DeviceDetails older) {
        if (older == null) {
            return this;
        }
        return new DeviceDetails(or(platform, older.platform), or(browser, older.browser), or(os, older.os),
            or(osVersion, older.osVersion), or(appVersion, older.appVersion), or(model, older.model),
            or(manufacturer, older.manufacturer), or(screen, older.screen), or(timezone, older.timezone),
            or(language, older.language), or(biometrics, older.biometrics), or(emulator, older.emulator), or(rooted, older.rooted));
    }

    private static <T> T or(T value, T fallback) {
        return value != null ? value : fallback;
    }

    private static String cap(String name) {
        return name.length() <= 100 ? name : name.substring(0, 100);
    }

    /** A declared text field: trimmed, without control characters, at most {@code max} characters. */
    private static String text(Map<?, ?> m, String field, int max) {
        if (!(m.get(field) instanceof String value)) {
            return null;
        }
        String clean = value.codePoints().filter(c -> !Character.isISOControl(c))
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
        if (clean.isEmpty()) {
            return null;
        }
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    private static Boolean flag(Map<?, ?> m, String field) {
        return m.get(field) instanceof Boolean b ? b : null;
    }
}
