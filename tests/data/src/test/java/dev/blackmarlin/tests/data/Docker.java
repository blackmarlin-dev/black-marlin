package dev.blackmarlin.tests.data;

import org.testcontainers.DockerClientFactory;

/** These suites need Docker for Postgres; without it they're skipped, not failed. */
final class Docker {

    private Docker() {
    }

    static boolean available() {
        return DockerClientFactory.instance().isDockerAvailable();
    }
}
