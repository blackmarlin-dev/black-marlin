package dev.blackmarlin.tests.mongo;

import org.testcontainers.DockerClientFactory;

/** These suites need Docker for MongoDB; without it they are skipped, not failed. */
final class Docker {
    private Docker() {
    }

    static boolean available() {
        String external = System.getenv("MONGO_URL");
        if (external != null && !external.isBlank()) return true;
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
