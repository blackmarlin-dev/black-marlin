package dev.blackmarlin.testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Finds the endpoint of the Docker context selected with {@code docker context use}, for
 * runtimes such as Colima, OrbStack or Rancher Desktop whose socket isn't
 * {@code /var/run/docker.sock}. Testcontainers reads {@code DOCKER_HOST} but not contexts, so
 * {@link DockerContextStrategy} uses this.
 */
final class DockerContext {

    private DockerContext() {
    }

    /**
     * The current context's Docker endpoint, or empty for the default context.
     *
     * @param dockerDir the {@code ~/.docker} folder
     * @param env       the environment, for {@code DOCKER_CONTEXT}
     */
    static Optional<String> endpoint(Path dockerDir, Map<String, String> env) {
        try {
            ObjectMapper json = new ObjectMapper();
            String name = env.get("DOCKER_CONTEXT");
            if (name == null) {
                Path config = dockerDir.resolve("config.json");
                if (!Files.isRegularFile(config)) {
                    return Optional.empty();
                }
                JsonNode current = json.readTree(Files.readString(config)).get("currentContext");
                name = current == null ? null : current.asString();
            }
            if (name == null || name.isBlank() || name.equals("default")) {
                return Optional.empty();
            }
            String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8)));
            Path meta = dockerDir.resolve("contexts/meta").resolve(id).resolve("meta.json");
            if (!Files.isRegularFile(meta)) {
                return Optional.empty();
            }
            JsonNode host = json.readTree(Files.readString(meta)).path("Endpoints").path("docker").path("Host");
            return host.isMissingNode() || host.asString().isBlank() ? Optional.empty() : Optional.of(host.asString());
        } catch (java.io.IOException | RuntimeException | NoSuchAlgorithmException e) {
            // An unreadable Docker config just means Testcontainers' own detection applies.
            return Optional.empty();
        }
    }
}
