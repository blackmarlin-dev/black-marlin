package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decrypts {@code secrets-<profile>.yml} for each active profile, from the classpath and then
 * {@code ./config}, with the private keys found in, in order:
 * <ol>
 *   <li>{@code MARLIN_SECRETS_KEY} (the environment, {@code .env}, or {@code --marlin.secrets.key=})</li>
 *   <li>the file named by {@code marlin.secrets.key-file}</li>
 *   <li>{@code .marlin/keys/<profile>.key}, which {@code marlin secrets init} writes for local use</li>
 * </ol>
 * Installed through {@link java.util.ServiceLoader}; apps don't call it.
 */
public final class AgeSecretSource implements SecretSource {

    @Override
    public void load(Context context, Sink sink) {
        for (String profile : context.profiles()) {
            String name = "secrets-" + profile + ".yml";
            List<Found> files = new ArrayList<>();
            try (InputStream in = context.loader().getResourceAsStream(name)) {
                if (in != null) {
                    files.add(new Found(name, new String(in.readAllBytes(), StandardCharsets.UTF_8)));
                }
            } catch (IOException e) {
                throw new ConfigException("Cannot read " + name + " from the classpath: " + e.getMessage(), e);
            }
            Path external = context.workingDir().resolve("config").resolve(name);
            if (Files.isRegularFile(external)) {
                try {
                    files.add(new Found("config/" + name, Files.readString(external)));
                } catch (IOException e) {
                    throw new ConfigException("Cannot read " + external + ": " + e.getMessage(), e);
                }
            }
            for (Found file : files) {
                decrypt(SecretsFile.parse(file.text(), file.name()), file.name(), profile, context, sink);
            }
        }
    }

    private record Found(String name, String text) {
    }

    private static void decrypt(SecretsFile file, String name, String profile, Context context, Sink sink) {
        if (file.secrets().isEmpty()) {
            return;
        }
        Keys keys = keys(profile, context);
        if (keys.identities().isEmpty()) {
            throw new ConfigException(name + " has " + count(file.secrets().size()) + ", but there's no key to decrypt "
                + (file.secrets().size() == 1 ? "it" : "them") + ". Set MARLIN_SECRETS_KEY to the " + profile
                + " profile's private key (AGE-SECRET-KEY-1...), or marlin.secrets.key-file to a file holding it."
                + " `marlin secrets init --profile " + profile + "` made the key and saved it in .marlin/keys/" + profile + ".key.");
        }
        for (Map.Entry<String, String> secret : file.secrets().entrySet()) {
            try {
                sink.put(secret.getKey(), SecretsFile.decrypt(secret.getValue(), keys.identities()), name);
            } catch (Exception e) {
                throw new ConfigException("Cannot decrypt " + secret.getKey() + " in " + name + " with the key from "
                    + String.join(" or ", keys.from()) + ": " + e.getMessage() + ". Use the " + profile + " profile's key, or"
                    + " set the value again with `marlin secrets set " + secret.getKey() + " --profile " + profile + "`.", e);
            }
        }
    }

    private record Keys(List<String> identities, Set<String> from) {
    }

    private static Keys keys(String profile, Context context) {
        List<String> identities = new ArrayList<>();
        Set<String> from = new LinkedHashSet<>();
        Optional<String> inline = context.setting().apply("marlin.secrets.key");
        if (inline.isPresent()) {
            add(identities, from, inline.get(), "MARLIN_SECRETS_KEY");
        }
        Optional<String> file = context.setting().apply("marlin.secrets.key-file");
        if (file.isPresent()) {
            Path path = context.workingDir().resolve(file.get().strip());
            if (!Files.isRegularFile(path)) {
                throw new ConfigException("marlin.secrets.key-file is " + file.get() + ", which isn't a file. Fix the path, or"
                    + " set MARLIN_SECRETS_KEY instead.");
            }
            add(identities, from, read(path), path.toString());
        }
        Path local = context.workingDir().resolve(".marlin/keys/" + profile + ".key");
        if (Files.isRegularFile(local)) {
            add(identities, from, read(local), ".marlin/keys/" + profile + ".key");
        }
        return new Keys(identities, from);
    }

    private static void add(List<String> identities, Set<String> from, String text, String source) {
        List<String> found = SecretsFile.identities(text);
        if (found.isEmpty()) {
            throw new ConfigException(source + " has no age private key. It should hold a line starting with AGE-SECRET-KEY-1,"
                + " as `marlin secrets init` prints.");
        }
        identities.addAll(found);
        from.add(source);
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new ConfigException("Cannot read the secrets key " + path + ": " + e.getMessage()
                + ". Check that the app's user can read it.", e);
        }
    }

    private static String count(int n) {
        return n == 1 ? "1 encrypted secret" : n + " encrypted secrets";
    }
}
