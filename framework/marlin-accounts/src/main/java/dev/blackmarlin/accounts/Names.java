package dev.blackmarlin.accounts;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Role and permission names stored space-separated in one column. */
final class Names {

    private Names() {
    }

    /** Names are stored space-separated, so they can't contain spaces. */
    static Set<String> requireNames(Set<String> names) {
        for (String name : names) {
            if (name.isBlank() || name.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Role and permission names can't be blank or contain spaces: \""
                    + name + "\". Use names like ORDERS_ADMIN or orders:write.");
            }
        }
        return names;
    }

    static String join(Set<String> names) {
        return names.stream().sorted().collect(Collectors.joining(" "));
    }

    static Set<String> split(String column) {
        if (column == null || column.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(column.trim().split("\\s+")).collect(Collectors.toUnmodifiableSet());
    }
}
