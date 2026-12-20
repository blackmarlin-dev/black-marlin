package dev.blackmarlin.core.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.NodeTuple;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import org.snakeyaml.engine.v2.nodes.SequenceNode;
import org.snakeyaml.engine.v2.schema.CoreSchema;

/**
 * Reads YAML 1.2 config files (SnakeYAML Engine) and flattens them to dotted keys:
 * {@code marlin: {server: {port: 8080}}} becomes {@code marlin.server.port = 8080}, and list items
 * become {@code key[0]}, {@code key[1]}.
 *
 * <p>Values keep their text exactly as written, so {@code version: 1.10} stays {@code "1.10"}; the
 * typed getters on {@link Config} convert them. An empty value, {@code ~} or {@code null} leaves
 * the key unset.
 */
final class Yaml {

    private static final int MAX_DEPTH = 64;

    private Yaml() {
    }

    static Map<String, String> parse(String text, String source) {
        rejectTabIndentation(text, source);
        LoadSettings settings = LoadSettings.builder()
            .setLabel(source)
            .setSchema(new CoreSchema())
            .setAllowRecursiveKeys(false)
            .build();
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (Node document : new Compose(settings).composeAllFromString(text)) {
                Map<String, String> values = new LinkedHashMap<>();
                if (document instanceof MappingNode root) {
                    flattenMapping(root, "", values, source, 0);
                } else if (!isNull(document)) {
                    throw new ConfigException(source + at(document.getStartMark())
                        + ": the top level must be 'key: value' entries, like `marlin:` or `app:`");
                }
                out.putAll(values); // a later document (after ---) overrides an earlier one
            }
        } catch (YamlEngineException e) {
            throw new ConfigException(source + " isn't valid YAML: " + e.getMessage().strip()
                + "\nFix the syntax at the position shown; quote values that contain ': ' or start with a special character.");
        }
        return out;
    }

    private static void flattenMapping(MappingNode node, String prefix, Map<String, String> out, String source, int depth) {
        checkDepth(node, source, depth);
        for (NodeTuple entry : node.getValue()) {
            if (!(entry.getKeyNode() instanceof ScalarNode keyNode)) {
                throw new ConfigException(source + at(entry.getKeyNode().getStartMark())
                    + ": keys must be plain names, like `port:`");
            }
            String key = prefix.isEmpty() ? keyNode.getValue() : prefix + "." + keyNode.getValue();
            if (out.containsKey(key) || hasChildren(out, key)) {
                throw new ConfigException(source + at(keyNode.getStartMark()) + ": '" + key
                    + "' is set twice. Keep one of them.");
            }
            flatten(entry.getValueNode(), key, out, source, depth + 1);
        }
    }

    private static void flatten(Node node, String key, Map<String, String> out, String source, int depth) {
        switch (node) {
            case MappingNode mapping -> flattenMapping(mapping, key, out, source, depth);
            case SequenceNode sequence -> {
                checkDepth(node, source, depth);
                List<Node> items = sequence.getValue();
                if (items.isEmpty()) {
                    // An empty list is a value, so a later file's [] can clear an earlier list.
                    out.put(key, "");
                }
                for (int i = 0; i < items.size(); i++) {
                    flatten(items.get(i), key + "[" + i + "]", out, source, depth + 1);
                }
            }
            case ScalarNode scalar -> {
                if (!isNull(scalar)) {
                    out.put(key, scalar.getValue());
                }
            }
            default -> throw new ConfigException(source + at(node.getStartMark()) + ": unsupported YAML value for '" + key + "'");
        }
    }

    private static boolean isNull(Node node) {
        if (!(node instanceof ScalarNode scalar) || !scalar.isPlain()) {
            return false;
        }
        String value = scalar.getValue();
        return value.isEmpty() || value.equals("~") || value.equals("null") || value.equals("Null") || value.equals("NULL");
    }

    private static boolean hasChildren(Map<String, String> out, String key) {
        for (String existing : out.keySet()) {
            if (existing.startsWith(key + ".") || existing.startsWith(key + "[")) {
                return true;
            }
        }
        return false;
    }

    private static void checkDepth(Node node, String source, int depth) {
        if (depth > MAX_DEPTH || node.isRecursive()) {
            throw new ConfigException(source + at(node.getStartMark())
                + ": config nests too deeply or refers to itself through an alias. Flatten it.");
        }
    }

    private static void rejectTabIndentation(String text, String source) {
        String[] lines = text.split("\\R", -1);
        for (int n = 0; n < lines.length; n++) {
            String line = lines[n];
            int i = 0;
            while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                if (line.charAt(i) == '\t') {
                    throw new ConfigException(source + " line " + (n + 1) + ": use spaces, not tabs, for indentation");
                }
                i++;
            }
        }
    }

    private static String at(Optional<Mark> mark) {
        return mark.map(m -> " line " + (m.getLine() + 1)).orElse("");
    }
}
