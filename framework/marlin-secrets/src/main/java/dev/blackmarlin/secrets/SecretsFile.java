package dev.blackmarlin.secrets;

import com.exceptionfactory.jagged.RecipientStanzaReader;
import com.exceptionfactory.jagged.RecipientStanzaWriter;
import com.exceptionfactory.jagged.framework.armor.ArmoredDecryptingChannelFactory;
import com.exceptionfactory.jagged.framework.armor.ArmoredEncryptingChannelFactory;
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaReaderFactory;
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaWriterFactory;
import dev.blackmarlin.core.config.ConfigException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

/**
 * A {@code secrets-<profile>.yml} file: key names in plain text, each value encrypted with
 * <a href="https://age-encryption.org">age</a> for the profile's public keys.
 *
 * <pre>{@code
 * # Secrets for the prod profile. Change one with: marlin secrets set <key> --profile prod
 * recipients:
 *   - age1ql3z7hjy54pw3hyww5ayyfg7zqgvc7w3j2elw8zmrj2kg5sfn9aqmcac8p
 * secrets:
 *   payments.api-key: |
 *     -----BEGIN AGE ENCRYPTED FILE-----
 *     ...
 *     -----END AGE ENCRYPTED FILE-----
 * }</pre>
 *
 * <p>Anyone with the file can add or change a value, because that needs only the public keys;
 * reading one needs a private key. A diff shows which keys changed, never what to.
 *
 * @param recipients the public keys ({@code age1...}) values are encrypted for
 * @param secrets    each key's armored, encrypted value
 */
public record SecretsFile(List<String> recipients, Map<String, String> secrets) {

    private static final Pattern IDENTITY = Pattern.compile("AGE-SECRET-KEY-1[0-9A-Z]+");
    private static final String ARMOR = "-----BEGIN AGE ENCRYPTED FILE-----";

    /**
     * Reads a file's text.
     *
     * @param yaml the file's contents
     * @param name the file's name, for messages
     * @return the file
     * @throws ConfigException when it isn't a secrets file, naming what's wrong
     */
    public static SecretsFile parse(String yaml, String name) {
        Object root;
        try {
            root = new Load(LoadSettings.builder().setLabel(name).build()).loadFromString(yaml);
        } catch (RuntimeException e) {
            throw new ConfigException(name + " isn't valid YAML: " + e.getMessage(), e);
        }
        if (root == null) {
            return new SecretsFile(List.of(), Map.of());
        }
        if (!(root instanceof Map<?, ?> top)) {
            throw new ConfigException(name + " should hold a recipients list and a secrets map. Recreate it with"
                + " `marlin secrets init`.");
        }
        for (Object key : top.keySet()) {
            if (!"recipients".equals(key) && !"secrets".equals(key)) {
                throw new ConfigException(name + " has '" + key + "', but a secrets file holds only recipients and secrets."
                    + " Put plain settings in application.yml.");
            }
        }
        List<String> recipients = new ArrayList<>();
        if (top.get("recipients") instanceof List<?> list) {
            list.forEach(r -> recipients.add(String.valueOf(r).strip()));
        }
        Map<String, String> secrets = new LinkedHashMap<>();
        if (top.get("secrets") instanceof Map<?, ?> map) {
            flatten("", map, secrets, name);
        } else if (top.get("secrets") != null) {
            throw new ConfigException(name + ": secrets should be a map of keys to encrypted values. Add values with"
                + " `marlin secrets set <key>`.");
        }
        return new SecretsFile(List.copyOf(recipients), secrets);
    }

    private static void flatten(String prefix, Map<?, ?> map, Map<String, String> out, String name) {
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = prefix + e.getKey();
            if (e.getValue() instanceof Map<?, ?> nested) {
                flatten(key + ".", nested, out, name);
            } else if (e.getValue() instanceof String text && text.strip().startsWith(ARMOR)) {
                out.put(key, text);
            } else {
                throw new ConfigException(name + ": " + key + " isn't encrypted. Remove it from the file, then add it with"
                    + " `marlin secrets set " + key + "`, which encrypts it.");
            }
        }
    }

    /**
     * The private keys ({@code AGE-SECRET-KEY-1...}) in a text, such as the contents of
     * {@code MARLIN_SECRETS_KEY} or an age identity file, which may have comments.
     *
     * @param text the text
     * @return the keys found, possibly none
     */
    public static List<String> identities(String text) {
        List<String> found = new ArrayList<>();
        Matcher m = IDENTITY.matcher(text);
        while (m.find()) {
            found.add(m.group());
        }
        return found;
    }

    /**
     * Encrypts a value for public keys, armored so it fits in YAML.
     *
     * @param value      the plain value
     * @param recipients public keys, {@code age1...}
     * @return the armored ciphertext
     * @throws GeneralSecurityException when a public key isn't valid
     */
    public static String encrypt(String value, List<String> recipients) throws GeneralSecurityException {
        List<RecipientStanzaWriter> writers = new ArrayList<>();
        for (String recipient : recipients) {
            writers.add(X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(recipient));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (WritableByteChannel channel = new ArmoredEncryptingChannelFactory().newEncryptingChannel(Channels.newChannel(out), writers);
             OutputStream stream = Channels.newOutputStream(channel)) {
            stream.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Encrypting in memory failed", e);
        }
        return out.toString(StandardCharsets.US_ASCII);
    }

    /**
     * Decrypts one armored value.
     *
     * @param armored    the ciphertext
     * @param identities private keys, {@code AGE-SECRET-KEY-1...}; any one that matches works
     * @return the plain value
     * @throws GeneralSecurityException when no key matches or the value was changed
     * @throws IOException              when the text isn't an armored age file
     */
    public static String decrypt(String armored, List<String> identities) throws GeneralSecurityException, IOException {
        List<RecipientStanzaReader> readers = new ArrayList<>();
        for (String identity : identities) {
            readers.add(X25519RecipientStanzaReaderFactory.newRecipientStanzaReader(identity));
        }
        InputStream in = new ByteArrayInputStream(armored.strip().getBytes(StandardCharsets.US_ASCII));
        try (ReadableByteChannel channel = new ArmoredDecryptingChannelFactory().newDecryptingChannel(Channels.newChannel(in), readers);
             InputStream plain = Channels.newInputStream(channel)) {
            return new String(plain.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
