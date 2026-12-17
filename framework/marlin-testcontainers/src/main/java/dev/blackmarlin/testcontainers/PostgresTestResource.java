package dev.blackmarlin.testcontainers;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testing.TestResource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts Postgres in a container for tests and points the app at it: {@code db.url},
 * {@code db.user} and {@code db.password}. Flyway then migrates it when the app starts, as in
 * production. One container serves the whole test run; Testcontainers removes it afterwards.
 *
 * <p>Adding {@code marlin-testcontainers} as a test dependency turns it on ({@code marlin add
 * postgres} does). Settings, in {@code application-test.yml}:
 *
 * <pre>
 * marlin:
 *   test:
 *     postgres:
 *       enabled: true                # false to test without a database
 *       image: postgres:17-alpine
 *       datasource: db               # the prefix of the app's database config
 * </pre>
 *
 * <p>Needs Docker (or a compatible runtime). The Docker context selected with {@code docker
 * context use} is honoured when {@code DOCKER_HOST} isn't set.
 */
public final class PostgresTestResource implements TestResource {

    /** The default image; override it with {@code marlin.test.postgres.image}. */
    public static final String DEFAULT_IMAGE = "postgres:17-alpine";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.testing");
    private static final Map<String, PostgreSQLContainer> RUNNING = new ConcurrentHashMap<>();

    /** Called by {@code TestApp} through {@link java.util.ServiceLoader}. */
    public PostgresTestResource() {
    }

    @Override
    public Map<String, String> start(Config config) {
        if (!config.getBoolean("marlin.test.postgres.enabled", true)) {
            return Map.of();
        }
        String datasource = config.getString("marlin.test.postgres.datasource", "db");
        String image = config.getString("marlin.test.postgres.image", DEFAULT_IMAGE);
        PostgreSQLContainer postgres = RUNNING.computeIfAbsent(image, PostgresTestResource::startContainer);
        return Map.of(
            datasource + ".url", postgres.getJdbcUrl(),
            datasource + ".user", postgres.getUsername(),
            datasource + ".password", postgres.getPassword());
    }

    private static PostgreSQLContainer startContainer(String image) {
        long start = System.nanoTime();
        PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"));
        try {
            postgres.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Tests need Docker to run Postgres (marlin-testcontainers), but it didn't start: "
                + firstLine(e) + ". Start Docker, or set marlin.test.postgres.enabled: false in application-test.yml to"
                + " test without a database (then also marlin.flyway.enabled: false).", e);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(postgres::stop));
        LOG.log(System.Logger.Level.INFO, "Started Postgres for tests (" + image + ") in "
            + (System.nanoTime() - start) / 1_000_000 + " ms");
        return postgres;
    }

    private static String firstLine(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
        String line = message.strip().lines().findFirst().orElse("");
        return line.endsWith(".") ? line.substring(0, line.length() - 1) : line;
    }
}
