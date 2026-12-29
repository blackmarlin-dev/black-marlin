package dev.blackmarlin.firebase;

import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Reading tokens and their claims, before and after the signature is checked. */
final class Claims {

    private Claims() {
    }

    /** A token's header or claims, unverified; empty when the token isn't a JWT. */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> part(String token, int index) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            Object parsed = Json.parse(new String(Base64.getUrlDecoder().decode(parts[index]), StandardCharsets.UTF_8));
            return parsed instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The names in these claims together; a claim is a list or a space-separated string, a dotted name a path. */
    static Set<String> names(Map<String, Object> claims, List<String> paths) {
        Set<String> names = new LinkedHashSet<>();
        for (String path : paths) {
            Object claim = claim(claims, path);
            if (claim instanceof Collection<?> list) {
                list.forEach(n -> names.add(String.valueOf(n)));
            } else if (claim instanceof String text) {
                for (String n : text.trim().split("\\s+")) {
                    if (!n.isEmpty()) {
                        names.add(n);
                    }
                }
            }
        }
        return names;
    }

    private static Object claim(Map<String, Object> claims, String path) {
        if (claims.containsKey(path)) {
            return claims.get(path);
        }
        Object at = claims;
        for (String part : path.split("\\.")) {
            if (!(at instanceof Map<?, ?> map)) {
                return null;
            }
            at = map.get(part);
        }
        return at;
    }

    /** A claim in seconds since 1970, or null. */
    static Long seconds(Map<String, Object> claims, String name) {
        return claims.get(name) instanceof Number n ? n.longValue() : null;
    }
}
