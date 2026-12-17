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

    public static final String VERSION = "0.1.0-SNAPSHOT";

    private Marlin() {
    }

    /**
     * Creates an app from a root module. Arguments may select profiles ({@code --profile=dev}) and
     * override config ({@code --marlin.server.port=9000}).
     */
    public static MarlinApp create(Class<?> root, String... args) {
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
        style.configure(root, app);
        return app;
    }
}
