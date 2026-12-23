package dev.blackmarlin.locks;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.Map;

/** Config for starting the test containers of marlin-testcontainers outside a test app. */
final class Containers {

    private Containers() {
    }

    static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), Containers.class.getClassLoader());
    }
}
