package dev.blackmarlin.testcontainers;

import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;
import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.dockerclient.InvalidConfigurationException;
import org.testcontainers.dockerclient.TransportConfig;

/**
 * Lets Testcontainers use the Docker context selected with {@code docker context use}, for
 * runtimes such as Colima, OrbStack or Rancher Desktop whose socket isn't
 * {@code /var/run/docker.sock}. Testcontainers finds it through {@link java.util.ServiceLoader};
 * it tries {@code DOCKER_HOST} and {@code ~/.testcontainers.properties} first.
 */
public final class DockerContextStrategy extends DockerClientProviderStrategy {

    private final Optional<String> host =
        DockerContext.endpoint(Path.of(System.getProperty("user.home"), ".docker"), System.getenv());

    /** Called by Testcontainers through {@link java.util.ServiceLoader}. */
    public DockerContextStrategy() {
    }

    @Override
    public String getDescription() {
        return "the current Docker context (" + host.orElse("none") + ")";
    }

    @Override
    protected boolean isApplicable() {
        return host.isPresent();
    }

    @Override
    protected int getPriority() {
        // Below DOCKER_HOST and user settings, above the default socket guesses.
        return 90;
    }

    @Override
    public TransportConfig getTransportConfig() throws InvalidConfigurationException {
        return TransportConfig.builder()
            .dockerHost(URI.create(host.orElseThrow(() -> new InvalidConfigurationException("no Docker context"))))
            .build();
    }
}
