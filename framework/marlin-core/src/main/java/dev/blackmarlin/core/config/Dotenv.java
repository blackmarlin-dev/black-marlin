package dev.blackmarlin.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Built-in dotenv support. Reads {@code .env}, then {@code .env.<profile>} for each active
 * profile, from the working directory. Later files override earlier ones. Real environment
 * variables always win over these values; {@link Config} applies that rule.
 */
public final class Dotenv {

    private Dotenv() {
    }

    /** Loads .env files for the given profiles. Missing files are skipped. */
    public static Map<String, String> load(Path directory, List<String> profiles) {
        Map<String, String> values = new LinkedHashMap<>();
        readInto(directory.resolve(".env"), values);
        for (String profile : profiles) {
            readInto(directory.resolve(".env." + profile), values);
        }
        return values;
    }

    static void readInto(Path file, Map<String, String> values) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).trim();
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    throw new ConfigException(file.getFileName() + " line " + (i + 1) + ": expected KEY=value");
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                } else {
                    int hash = value.indexOf(" #");
                    if (hash >= 0) {
                        value = value.substring(0, hash).trim();
                    }
                }
                values.put(key, value);
            }
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + file, e);
        }
    }
}
