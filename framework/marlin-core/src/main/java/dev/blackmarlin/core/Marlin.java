package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Style;
import java.util.ServiceLoader;

/**
 * Entry point. NestJS style, the default:
 *
 * <pre>{@code
 * void main(String[] args) {
 *     Marlin.create(AppModule.class, args).listen();
 * }
 * }</pre>
 *
 * <p>The Express style ({@code Marlin.app()}) follows the NestJS style; see
 * {@code marlin-style-express}.
 */
public final class Marlin {

    public static final String VERSION = "0.1.0";

    /**
     * The port an app listens on when {@code marlin.server.port} isn't set: 6275, "MARL" on a phone
     * keypad, in IANA's unassigned 6270-6299 block, so it rarely meets another program the way 8080
     * does. In dev, {@code marlin dev} moves to the next free port up to {@link #LAST_PORT}.
     */
    public static final int DEFAULT_PORT = 6275;

    /** The last port of Marlin's range, 6275-6299: workspace apps and {@code marlin dev} pick from it. */
    public static final int LAST_PORT = 6299;

    private Marlin() {
    }

    /**
     * Creates an app from a root module. Arguments may select profiles ({@code --profile=dev}) and
     * override config ({@code --marlin.server.port=9000}).
     */
    public static MarlinApp create(Class<?> root, String... args) {
        return create(root, app -> { }, args);
    }

    /**
     * Like {@link #create(Class, String...)}, but runs {@code beforeWiring} once config is loaded
     * and before any provider is created. Tests use it to replace providers with
     * {@code app.container().override(...)}; {@code TestApp.builder(...)} does this for you.
     *
     * @param root         the root module
     * @param beforeWiring runs before the modules are wired
     * @param args         profiles and config overrides
     * @return the app, not yet listening
     */
    public static MarlinApp create(Class<?> root, java.util.function.Consumer<MarlinApp> beforeWiring, String... args) {
        // Started from main: a startup error that names its fix is logged without the stack trace.
        StartupFailure.install(args);
        boolean check = ConfigCheck.requested(args);
        if (!check && !AotTraining.requested(args)) {
            return wire(root, beforeWiring, args);
        }
        try {
            return wire(root, beforeWiring, args);
        } catch (RuntimeException | Error e) {
            if (check) {
                ConfigCheck.failed(e);
            } else {
                AotTraining.stopped(e);
            }
            throw e;
        }
    }

    private static MarlinApp wire(Class<?> root, java.util.function.Consumer<MarlinApp> beforeWiring, String... args) {
        Config config = Config.load(args);
        MarlinApp app = new MarlinApp(config);
        Style style = ServiceLoader.load(Style.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(s -> s.supports(root))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("No style can start " + root.getName() + ". For a @Module class,"
                + " add dev.blackmarlin:marlin-style-modules and run the processor"
                + " (annotationProcessor(\"dev.blackmarlin:marlin-processor\")). Then rebuild."));
        app.styleName(style.name());
        app.basePackage(root.getPackageName());
        beforeWiring.accept(app);
        style.configure(root, app);
        return app;
    }
}
