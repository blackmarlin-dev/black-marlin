package dev.blackmarlin.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Resolves active profiles. In order of precedence: a {@code --profile=a,b} argument, then the
 * {@code MARLIN_PROFILE} environment variable. No profile means only {@code application.yml}.
 *
 * <p>{@code marlin start prod} sets {@code MARLIN_PROFILE=prod}; in production run
 * {@code MARLIN_PROFILE=prod java -jar app.jar} or {@code java -jar app.jar --profile=prod}.
 */
public final class Profiles {

    public static final String ENV_VAR = "MARLIN_PROFILE";

    private Profiles() {
    }

    public static List<String> resolve(String[] args, Map<String, String> env) {
        for (String arg : args) {
            if (arg.startsWith("--profile=")) {
                return split(arg.substring("--profile=".length()));
            }
        }
        String fromEnv = env.get(ENV_VAR);
        return fromEnv == null ? List.of() : split(fromEnv);
    }

    static List<String> split(String value) {
        List<String> profiles = new ArrayList<>();
        for (String part : value.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (!p.matches("[A-Za-z0-9_-]+")) {
                throw new ConfigException("Invalid profile name '" + p
                    + "'. Use letters, digits, '-' and '_' only.");
            }
            profiles.add(p);
        }
        return List.copyOf(profiles);
    }
}
