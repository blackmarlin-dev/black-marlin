package dev.blackmarlin.access;

import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The roles, permissions and groups the app's code names: in routes, catalogs and group
 * definitions. Read from the {@code marlin-metadata.json} files the processor writes.
 */
public record AccessNames(Set<String> roles, Set<String> permissions, Map<String, Group> groups) {

    /** A group as the code defines it. {@code kind} is {@code "role"} or {@code "permission"}. */
    public record Group(String name, String kind, List<String> members, boolean stored) {

        public Group {
            members = List.copyOf(members);
        }
    }

    public AccessNames {
        roles = Set.copyOf(roles);
        permissions = Set.copyOf(permissions);
        groups = Map.copyOf(groups);
    }

    /** The group of this kind and name, if the code defines one. */
    public Optional<Group> group(String kind, String name) {
        return Optional.ofNullable(groups.get(kind + ":" + name));
    }

    /** Every metadata file on the class path, merged. */
    public static AccessNames fromClassPath(ClassLoader loader) {
        Set<String> roles = new TreeSet<>();
        Set<String> permissions = new TreeSet<>();
        Map<String, Group> groups = new TreeMap<>();
        try {
            Enumeration<URL> files = loader.getResources("META-INF/marlin/marlin-metadata.json");
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    read(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)), roles, permissions, groups);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read META-INF/marlin/marlin-metadata.json. "
                    + "Rebuild the app so the annotation processor writes it, and check it is on the class path.", e);
        }
        return new AccessNames(roles, permissions, groups);
    }

    @SuppressWarnings("unchecked")
    private static void read(Object parsed, Set<String> roles, Set<String> permissions, Map<String, Group> groups) {
        Map<String, Object> metadata = (Map<String, Object>) parsed;
        for (Map<String, Object> route : (List<Map<String, Object>>) metadata.getOrDefault("routes", List.of())) {
            Map<String, Object> access = (Map<String, Object>) route.getOrDefault("access", Map.of());
            roles.addAll((List<String>) access.getOrDefault("roles", List.of()));
            permissions.addAll((List<String>) access.getOrDefault("permissions", List.of()));
        }
        Map<String, Object> catalog = (Map<String, Object>) metadata.get("catalog");
        if (catalog != null) {
            if (catalog.get("roles") instanceof List<?> listed) {
                roles.addAll((List<String>) listed);
            }
            if (catalog.get("permissions") instanceof List<?> listed) {
                permissions.addAll((List<String>) listed);
            }
        }
        for (Map<String, Object> g : (List<Map<String, Object>>) metadata.getOrDefault("groups", List.of())) {
            String kind = (String) g.get("kind");
            List<String> members = (List<String>) g.getOrDefault("members", List.of());
            Group group = new Group((String) g.get("name"), kind, members, Boolean.TRUE.equals(g.get("stored")));
            groups.put(kind + ":" + group.name(), group);
            (kind.equals("role") ? roles : permissions).addAll(members);
        }
    }
}
