package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntConsumer;

/**
 * One-off commands, {@code --marlin.run=<name>}: the app starts as far as its startup tasks
 * (migrations), runs the command a module added with {@link MarlinApp#command}, and exits with its
 * code, without opening the port or running {@code onStart}.
 */
final class OneOff {

    /** Where a command ends; tests replace it. */
    static IntConsumer exit = System::exit;

    record Registered(String description, MarlinApp.Command command) {
    }

    private OneOff() {
    }

    static Optional<String> requested(Config config) {
        return config.lookup("marlin.run").map(String::trim).filter(name -> !name.isEmpty());
    }

    static void run(String name, Map<String, Registered> commands) {
        Registered registered = commands.get(name);
        if (registered == null) {
            System.err.println(commands.isEmpty()
                ? "No command '" + name + "': this app has none. Modules add them, such as seed from marlin-data (`marlin add postgres`)."
                : "No command '" + name + "'. This app has:\n" + list(commands));
            System.err.flush();
            exit.accept(2);
            return;
        }
        int code;
        try {
            code = registered.command().run();
        } catch (Exception | Error e) {
            System.err.println(name + " failed: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            code = 1;
        }
        System.out.flush();
        System.err.flush();
        exit.accept(code);
    }

    private static String list(Map<String, Registered> commands) {
        StringBuilder out = new StringBuilder();
        commands.forEach((name, r) -> out.append("  ").append(name).append("  ").append(r.description()).append('\n'));
        return out.toString().stripTrailing();
    }
}
