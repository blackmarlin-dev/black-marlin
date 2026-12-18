package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.ConfigRecords;
import dev.blackmarlin.core.inject.Container;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/**
 * Check-only startup, {@code --marlin.config.check=true} (or {@code MARLIN_CONFIG_CHECK=true}),
 * which {@code marlin config check --strict} runs before a deploy: config loads with its secret
 * stores and encrypted files, modules are wired so their {@code @Config} records are read, and
 * features install. Then the app exits, 0 or 1, before startup tasks (migrations), {@code onStart}
 * and the port.
 */
final class ConfigCheck {

    /** Where the check ends; tests replace it. */
    static IntConsumer exit = System::exit;

    private ConfigCheck() {
    }

    static boolean requested(String[] args) {
        for (String arg : args) {
            if (arg.equalsIgnoreCase("--marlin.config.check=true")) {
                return true;
            }
        }
        return "true".equalsIgnoreCase(System.getenv("MARLIN_CONFIG_CHECK"));
    }

    static boolean requested(Config config) {
        return config.lookup("marlin.config.check").map("true"::equalsIgnoreCase).orElse(false);
    }

    /** Prints why startup would fail, and exits 1. */
    static void failed(Throwable e) {
        Throwable cause = e;
        while (!(cause instanceof ConfigException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = (cause instanceof ConfigException ? cause : e).getMessage();
        System.err.println("Config check failed: startup would stop with:\n  " + String.valueOf(message).replace("\n", "\n  "));
        System.err.flush();
        exit.accept(1);
    }

    /** Prints what was read, and exits 0. */
    static void passed(Config config, Container container) {
        System.out.println(report(config, container));
        System.out.flush();
        exit.accept(0);
    }

    static String report(Config config, Container container) {
        List<String> records = container.find(ConfigRecords.class).map(ConfigRecords::all).orElse(List.of()).stream()
            .map(b -> b.value().getClass().getSimpleName()).toList();
        Map<String, Integer> secrets = new LinkedHashMap<>();
        for (String key : config.storedSecrets()) {
            // A key the environment overrides isn't read from the store.
            config.source(key).ifPresent(source -> secrets.merge(source, 1, Integer::sum));
        }
        StringBuilder out = new StringBuilder("Config check passed for "
            + (config.profiles().isEmpty() ? "the base config" : "profile " + String.join(",", config.profiles())) + ".\n");
        out.append("  @Config records read: ").append(records.isEmpty() ? "none" : String.join(", ", records)).append('\n');
        out.append("  Secrets: ").append(secrets.isEmpty() ? "none" : String.join("; ", secrets.entrySet().stream()
            .map(e -> e.getValue() + (e.getValue() == 1 ? " key from " : " keys from ") + e.getKey()).toList())).append('\n');
        config.secretsPoll().ifPresent(p -> out.append("  Secret stores are read again every ").append(p).append(".\n"));
        out.append("Nothing was started: no migrations, no onStart, no port.");
        return out.toString();
    }
}
