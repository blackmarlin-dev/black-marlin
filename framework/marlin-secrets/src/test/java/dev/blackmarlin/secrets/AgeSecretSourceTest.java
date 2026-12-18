package dev.blackmarlin.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.exceptionfactory.jagged.x25519.X25519KeyPairGenerator;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** secrets-<profile>.yml: decrypted at startup with the profile's key, masked, and below the environment. */
class AgeSecretSourceTest {

    private static final ClassLoader LOADER = AgeSecretSourceTest.class.getClassLoader();

    private static KeyPair keys() throws Exception {
        return new X25519KeyPairGenerator().generateKeyPair();
    }

    private static void write(Path dir, KeyPair keys, Map<String, String> plain) throws Exception {
        String recipient = keys.getPublic().toString();
        StringBuilder yaml = new StringBuilder("# Secrets for the prod profile.\nrecipients:\n  - " + recipient + "\nsecrets:\n");
        for (Map.Entry<String, String> e : plain.entrySet()) {
            yaml.append("  ").append(e.getKey()).append(": |\n");
            SecretsFile.encrypt(e.getValue(), List.of(recipient)).lines().forEach(l -> yaml.append("    ").append(l).append('\n'));
        }
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application-prod.yml"), "payments:\n  url: https://pay\n");
        Files.writeString(dir.resolve("config/secrets-prod.yml"), yaml);
    }

    private static Config load(Path dir, Map<String, String> env) {
        return Config.load(dir, new String[] {"--profile=prod"}, env, LOADER);
    }

    @Test
    void valuesAreDecryptedWithTheProfilesKeyAndMasked(@TempDir Path dir) throws Exception {
        KeyPair keys = keys();
        write(dir, keys, Map.of("payments.api-key", "sk_live_1", "db.password", "p@ss ${not-a-placeholder}"));
        Config config = load(dir, Map.of("MARLIN_SECRETS_KEY", "# prod\n" + keys.getPrivate() + "\n"));
        assertEquals("sk_live_1", config.lookup("payments.api-key").orElseThrow());
        assertEquals("p@ss ${not-a-placeholder}", config.get("db.password").orElseThrow());
        assertEquals("config/secrets-prod.yml", config.source("payments.api-key").orElseThrow());
        assertTrue(config.isSecret("db.password"));
        assertEquals("******", config.describe().get("payments.api-key"));
        assertEquals("https://pay", config.describe().get("payments.url"));

        Config overridden = load(dir, Map.of("MARLIN_SECRETS_KEY", keys.getPrivate().toString(), "DB_PASSWORD", "from-env"));
        assertEquals("from-env", overridden.get("db.password").orElseThrow(), "the environment wins over the file");
    }

    @Test
    void theLocalKeyFileWorksForDevelopment(@TempDir Path dir) throws Exception {
        KeyPair keys = keys();
        write(dir, keys, Map.of("payments.api-key", "sk_test_1"));
        Files.createDirectories(dir.resolve(".marlin/keys"));
        Files.writeString(dir.resolve(".marlin/keys/prod.key"), keys.getPrivate() + "\n");
        assertEquals("sk_test_1", load(dir, Map.of()).get("payments.api-key").orElseThrow());
    }

    @Test
    void withoutAKeyStartupSaysWhereToPutIt(@TempDir Path dir) throws Exception {
        write(dir, keys(), Map.of("payments.api-key", "sk_live_1"));
        ConfigException e = assertThrows(ConfigException.class, () -> load(dir, Map.of()));
        assertEquals("config/secrets-prod.yml has 1 encrypted secret, but there's no key to decrypt it. Set MARLIN_SECRETS_KEY"
            + " to the prod profile's private key (AGE-SECRET-KEY-1...), or marlin.secrets.key-file to a file holding it."
            + " `marlin secrets init --profile prod` made the key and saved it in .marlin/keys/prod.key.", e.getMessage());
    }

    @Test
    void theWrongKeyNamesTheSecretAndTheFix(@TempDir Path dir) throws Exception {
        write(dir, keys(), Map.of("payments.api-key", "sk_live_1"));
        ConfigException e = assertThrows(ConfigException.class,
            () -> load(dir, Map.of("MARLIN_SECRETS_KEY", keys().getPrivate().toString())));
        assertTrue(e.getMessage().startsWith("Cannot decrypt payments.api-key in config/secrets-prod.yml with the key from"
            + " MARLIN_SECRETS_KEY: "), e.getMessage());
        assertTrue(e.getMessage().endsWith(". Use the prod profile's key, or set the value again with"
            + " `marlin secrets set payments.api-key --profile prod`."), e.getMessage());
        ConfigException notAKey = assertThrows(ConfigException.class, () -> load(dir, Map.of("MARLIN_SECRETS_KEY", "hunter2")));
        assertEquals("MARLIN_SECRETS_KEY has no age private key. It should hold a line starting with AGE-SECRET-KEY-1,"
            + " as `marlin secrets init` prints.", notAKey.getMessage());
    }

    @Test
    void aPlainValueInTheFileIsRefused() {
        ConfigException e = assertThrows(ConfigException.class,
            () -> SecretsFile.parse("recipients: []\nsecrets:\n  payments.api-key: sk_live_1\n", "secrets-prod.yml"));
        assertEquals("secrets-prod.yml: payments.api-key isn't encrypted. Remove it from the file, then add it with"
            + " `marlin secrets set payments.api-key`, which encrypts it.", e.getMessage());
        ConfigException other = assertThrows(ConfigException.class,
            () -> SecretsFile.parse("recipients: []\nshop:\n  name: x\n", "secrets-prod.yml"));
        assertEquals("secrets-prod.yml has 'shop', but a secrets file holds only recipients and secrets. Put plain settings in"
            + " application.yml.", other.getMessage());
    }

    @Test
    void anyOfSeveralRecipientsCanDecrypt() throws Exception {
        KeyPair ops = keys();
        KeyPair ci = keys();
        String armored = SecretsFile.encrypt("v", List.of(ops.getPublic().toString(), ci.getPublic().toString()));
        assertTrue(armored.startsWith("-----BEGIN AGE ENCRYPTED FILE-----"));
        assertEquals("v", SecretsFile.decrypt(armored, List.of(ci.getPrivate().toString())));
        assertEquals("v", SecretsFile.decrypt(armored, List.of(ops.getPrivate().toString())));
    }
}
