package dev.blackmarlin.core.config;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the YAML subset Black Marlin config files use: nested maps by indentation, scalar values,
 * lists of scalars, quotes and comments. Values are flattened to dotted keys, so
 * {@code marlin: {server: {port: 8080}}} becomes {@code marlin.server.port = 8080} and list
 * items become {@code key[0]}, {@code key[1]}.
 *
 * <p>Placeholder for the 0.x skeleton; a full YAML parser replaces it before 1.0.
 */
final class MiniYaml {

    private MiniYaml() {
    }

    private record Level(int indent, String prefix) {
    }

    static Map<String, String> parse(String text, String source) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Integer> listCounters = new HashMap<>();
        Deque<Level> stack = new ArrayDeque<>();
        stack.push(new Level(-1, ""));

        String[] lines = text.split("\\R", -1);
        for (int n = 0; n < lines.length; n++) {
            String line = stripComment(lines[n]);
            if (line.isBlank() || line.trim().equals("---")) {
                continue;
            }
            if (line.indexOf('\t') >= 0 && line.substring(0, firstNonSpace(line)).indexOf('\t') >= 0) {
                throw new ConfigException(source + " line " + (n + 1) + ": use spaces, not tabs, for indentation");
            }
            int indent = firstNonSpace(line);
            String content = line.trim();

            while (stack.peek().indent() >= indent) {
                stack.pop();
            }
            String parent = stack.peek().prefix();

            if (content.startsWith("- ") || content.equals("-")) {
                if (parent.isEmpty()) {
                    throw new ConfigException(source + " line " + (n + 1) + ": a list item needs a key above it");
                }
                int index = listCounters.merge(parent, 1, Integer::sum) - 1;
                out.put(parent + "[" + index + "]", unquote(content.substring(1).trim()));
                continue;
            }

            int colon = keySeparator(content);
            if (colon < 0) {
                throw new ConfigException(source + " line " + (n + 1) + ": expected 'key: value'");
            }
            String key = unquote(content.substring(0, colon).trim());
            String value = content.substring(colon + 1).trim();
            String fullKey = parent.isEmpty() ? key : parent + "." + key;
            if (value.isEmpty()) {
                stack.push(new Level(indent, fullKey));
            } else {
                out.put(fullKey, unquote(value));
            }
        }
        return out;
    }

    private static int firstNonSpace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    /** Finds the ':' that ends the key, ignoring colons inside quotes or values like URLs. */
    private static int keySeparator(String content) {
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\'' && !dbl) {
                single = !single;
            } else if (c == '"' && !single) {
                dbl = !dbl;
            } else if (c == ':' && !single && !dbl
                && (i == content.length() - 1 || content.charAt(i + 1) == ' ')) {
                return i;
            }
        }
        return -1;
    }

    private static String stripComment(String line) {
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !dbl) {
                single = !single;
            } else if (c == '"' && !single) {
                dbl = !dbl;
            } else if (c == '#' && !single && !dbl && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String value) {
        if (value.length() >= 2
            && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
