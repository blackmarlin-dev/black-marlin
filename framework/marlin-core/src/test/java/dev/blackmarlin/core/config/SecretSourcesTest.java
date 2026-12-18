package dev.blackmarlin.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Secret files, SecretSource modules, and masking whatever a secret source sets. */
class SecretSourcesTest {

    private static final ClassLoader LOADER = SecretSourcesTest.class.getClassLoader();

    private static Path folder(Path dir, Map<String, String> files) throws Exception {
        Path secrets = Files.createDirectories(dir.resolve("secrets"));
        for (Map.Entry<String, String> f : files.entrySet()) {
            Files.writeString(secrets.resolve(f.getKey()), f.getValue());
        }
        return secrets;
    }

    @Test
    void secretFilesSitAboveYamlAndBelowTheEnvironment(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), "db:\n  password: from-yaml\n  user: app\nshop:\n  name: north\n");
        Path secrets = folder(dir, Map.of(
            "shop.name", "south\n",
            "payments.api-key", "k-${NOT_A_PLACEHOLDER}\r\n",
            "DB_PASSWORD", "from-file",
            "stripe_webhook", "whsec",
            ".hidden", "ignored"));
        Files.createDirectories(secrets.resolve("..data"));

        Config config = Config.load(dir, new String[] {"--marlin.secrets.dirs=secrets"}, Map.of(), LOADER);
        assertEquals("south", config.get("shop.name").orElseThrow());
        assertEquals("secret file " + secrets.resolve("shop.name"), config.source("shop.name").orElseThrow());
        assertEquals("k-${NOT_A_PLACEHOLDER}", config.get("payments.api-key").orElseThrow(), "a secret is taken as written");
        assertEquals("from-file", config.get("db.password").orElseThrow(), "a file named like a variable sets a YAML key");
        assertEquals("whsec", config.lookup("stripe.webhook").orElseThrow(), "and a key no YAML line mentions");
        assertEquals("secret file " + secrets.resolve("stripe_webhook"), config.lookupSource("stripe.webhook").orElseThrow());
        assertFalse(config.keys().contains(".hidden"));
        assertEquals(List.of(secrets), config.secretDirs());

        assertTrue(config.isSecret("shop.name"), "whatever a secret source sets is masked, whatever its name");
        assertTrue(config.isSecret("stripe.webhook"));
        assertFalse(config.isSecret("db.user"));
        assertEquals("******", config.describe().get("shop.name"));
        assertEquals("app", config.describe().get("db.user"));

        Config overridden = Config.load(dir, new String[] {"--marlin.secrets.dirs=secrets"}, Map.of("SHOP_NAME", "east"), LOADER);
        assertEquals("east", overridden.get("shop.name").orElseThrow());
        assertEquals("environment SHOP_NAME", overridden.source("shop.name").orElseThrow());
    }

    @Test
    void aMissingSecretsFolderNamesTheFix(@TempDir Path dir) {
        ConfigException e = assertThrows(ConfigException.class,
            () -> Config.load(dir, new String[] {"--marlin.secrets.dirs=/no/such/folder"}, Map.of(), LOADER));
        assertEquals("marlin.secrets.dirs lists /no/such/folder, which isn't a folder. Fix the path, or remove it from"
            + " marlin.secrets.dirs.", e.getMessage());
    }

    @Test
    void anEncryptedFileNeedsMarlinSecrets(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application-prod.yml"), "shop:\n  name: north\n");
        Files.writeString(dir.resolve("config/secrets-prod.yml"), "recipients: []\nsecrets: {}\n");
        ConfigException e = assertThrows(ConfigException.class,
            () -> Config.load(dir, new String[] {"--profile=prod"}, Map.of(), LOADER));
        assertEquals("secrets-prod.yml holds encrypted secrets, but marlin-secrets, which decrypts them, isn't installed."
            + " Run `marlin add secrets`, or add dev.blackmarlin:marlin-secrets to the dependencies.", e.getMessage());
    }

    /** Listed in a META-INF/services file the test writes. */
    public static final class FakeSource implements SecretSource {
        @Override
        public void load(Context context, Sink sink) {
            sink.put("shop.token", "t-" + context.profiles() + "-" + context.setting().apply("fake.suffix").orElse("none"),
                "fake vault");
        }
    }

    @Test
    void modulesAddSourcesThroughTheServiceLoader(@TempDir Path dir) throws Exception {
        Path services = Files.createDirectories(dir.resolve("classes/META-INF/services"));
        Files.writeString(services.resolve(SecretSource.class.getName()), FakeSource.class.getName() + "\n");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.resolve("classes").toUri().toURL()}, LOADER)) {
            Config config = Config.load(dir, new String[] {"--fake.suffix=x"}, Map.of("SHOP_TOKEN_TTL", "1"), loader);
            assertEquals("t-[]-x", config.get("shop.token").orElseThrow());
            assertEquals("fake vault", config.source("shop.token").orElseThrow());
            assertTrue(config.isSecret("shop.token"));
        }
    }

    /** A store whose value the test changes; it asks to be polled every 50 ms. */
    public static final class PolledSource implements SecretSource {
        static final java.util.concurrent.atomic.AtomicReference<String> VALUE = new java.util.concurrent.atomic.AtomicReference<>("v1");

        @Override
        public void load(Context context, Sink sink) {
            sink.put("shop.api-key", VALUE.get(), "polled store");
        }

        @Override
        public java.util.Optional<java.time.Duration> poll(Context context) {
            return java.util.Optional.of(java.time.Duration.ofMillis(50));
        }
    }

    @Test
    void aStoreThatAsksToBePolledReloadsOnItsOwn(@TempDir Path dir) throws Exception {
        Path services = Files.createDirectories(dir.resolve("classes/META-INF/services"));
        Files.writeString(services.resolve(SecretSource.class.getName()), PolledSource.class.getName() + "\n");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.resolve("classes").toUri().toURL()}, LOADER)) {
            Config config = Config.load(dir, new String[] {"--marlin.config.reload.watch=false"}, Map.of(), loader);
            assertEquals(java.util.Optional.of(java.time.Duration.ofMillis(50)), config.secretsPoll());
            ConfigReloader reloader = new ConfigReloader(config, new dev.blackmarlin.core.inject.Container());
            reloader.onStart();
            try {
                PolledSource.VALUE.set("v2");
                java.time.Instant deadline = java.time.Instant.now().plusSeconds(10);
                while (reloader.version() == 1 && java.time.Instant.now().isBefore(deadline)) {
                    Thread.sleep(20);
                }
                assertEquals(2, reloader.version());
                assertEquals("v2", reloader.current().get("shop.api-key").orElseThrow());
                assertEquals("a poll of the secret stores", reloader.history().getLast().trigger());
            } finally {
                reloader.onStop();
            }
        }
    }

    @Test
    void aSecretNeverShowsItself() {
        Secret secret = Secret.of("hunter2");
        assertEquals("******", secret.toString());
        assertEquals("hunter2", secret.reveal());
        assertEquals(Secret.of("hunter2"), secret);
        assertFalse(Secret.of("hunter3").equals(secret));
        assertEquals(Secret.of("a").hashCode(), Secret.of("b").hashCode());
    }
}
