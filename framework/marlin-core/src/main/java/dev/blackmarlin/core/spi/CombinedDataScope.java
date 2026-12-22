package dev.blackmarlin.core.spi;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Several {@link DataScope}s as one, such as marlin-data's {@code Tenants} beside marlin-mongo's
 * {@code MongoTenants}. When they agree (the usual case: both read the same tenant), the scope is
 * their common value. When they differ, it lists each one's value, so a cache entry or an event
 * is keyed by all of them and {@link #runIn} hands each its own value back.
 */
final class CombinedDataScope implements DataScope {
    private static final String PREFIX = "scopes:";

    private final List<DataScope> scopes;

    CombinedDataScope(List<? extends DataScope> scopes) {
        this.scopes = List.copyOf(scopes);
    }

    @Override
    public String dataScope() {
        List<String> values = new ArrayList<>(scopes.size());
        for (DataScope scope : scopes) {
            values.add(scope.dataScope());
        }
        List<String> distinct = values.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return null;
        }
        if (distinct.size() == 1) {
            return distinct.getFirst();
        }
        // Each value as <length>:<value>; (or -; for none), so values may contain any character.
        StringBuilder encoded = new StringBuilder(PREFIX);
        for (String value : values) {
            encoded.append(value == null ? "-" : value.length() + ":" + value).append(';');
        }
        return encoded.toString();
    }

    @Override
    public <T> T runIn(String scope, Callable<T> work) throws Exception {
        List<String> parts = decode(scope);
        Callable<T> call = work;
        for (int i = scopes.size() - 1; i >= 0; i--) {
            DataScope each = scopes.get(i);
            String part = parts.get(i);
            Callable<T> inner = call;
            call = () -> each.runIn(part, inner);
        }
        return call.call();
    }

    /** One value per scope: decoded from a combined scope, or the same value for each. */
    private List<String> decode(String scope) {
        List<String> same = new ArrayList<>(scopes.size());
        for (int i = 0; i < scopes.size(); i++) {
            same.add(scope);
        }
        if (scope == null || !scope.startsWith(PREFIX)) {
            return same;
        }
        List<String> parts = new ArrayList<>(scopes.size());
        int at = PREFIX.length();
        try {
            while (at < scope.length()) {
                if (scope.charAt(at) == '-') {
                    parts.add(null);
                    at += 1;
                } else {
                    int colon = scope.indexOf(':', at);
                    int length = Integer.parseInt(scope.substring(at, colon));
                    parts.add(scope.substring(colon + 1, colon + 1 + length));
                    at = colon + 1 + length;
                }
                if (scope.charAt(at) != ';') {
                    return same;
                }
                at += 1;
            }
        } catch (RuntimeException malformed) {
            return same;
        }
        return parts.size() == scopes.size() ? parts : same;
    }
}
