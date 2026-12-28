package dev.blackmarlin.openapi;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * Serves the OpenAPI spec and Swagger UI. Both are on in the {@code dev} profile and off
 * elsewhere unless enabled:
 *
 * <pre>
 * marlin:
 *   openapi:
 *     enabled: true      # /openapi.json, and /asyncapi.json when the app has Kafka events
 *     ui: true           # /docs
 * </pre>
 *
 * <p>The spec is built from {@code marlin-metadata.json}, which the processor writes at compile
 * time, so nothing is scanned at runtime. Swagger UI is bundled; no CDN is used.
 */
public final class OpenApiFeature implements Feature {

    private static final String ASSETS = "META-INF/marlin/swagger-ui/";

    @Override
    public String name() {
        return "openapi";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        boolean dev = config.hasProfile("dev");
        boolean enabled = config.getBoolean("marlin.openapi.enabled", dev);
        boolean ui = config.getBoolean("marlin.openapi.ui", dev);
        if (!enabled && !ui) {
            return;
        }
        String specPath = config.getString("marlin.openapi.path", "/openapi.json");
        String uiPath = config.getString("marlin.openapi.ui-path", "/docs");

        // Built on the first request: security schemes come from the authenticators, known once the app starts.
        LazySpec spec = new LazySpec(app);
        app.internalRoute(HttpMethod.GET, specPath, ctx -> ctx.bytes(spec.get(), "application/json"), "marlin-openapi#spec");

        // Apps with Kafka events also get an AsyncAPI document of their topics.
        java.util.List<java.util.Map<String, Object>> metadata = AsyncApiBuilder.metadata(OpenApiFeature.class.getClassLoader());
        if (enabled && AsyncApiBuilder.hasEvents(metadata)) {
            String asyncPath = config.getString("marlin.asyncapi.path", "/asyncapi.json");
            String name = config.getString("app.name", "Black Marlin app");
            AsyncApiBuilder.App about = new AsyncApiBuilder.App(name, config.getString("app.version", "0.1.0"),
                config.get("marlin.kafka.bootstrap-servers").orElse(null),
                config.get("marlin.kafka.group-id").orElse(name),
                "minor-units".equals(config.getString("marlin.money.json", "decimal-string")));
            byte[] doc = ScopedValue.where(SpecBuilder.DECIMAL_STRINGS, config.getBoolean("marlin.json.big-decimal-as-string", false))
                .call(() -> AsyncApiBuilder.build(metadata, about)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            app.internalRoute(HttpMethod.GET, asyncPath, ctx -> ctx.bytes(doc, "application/json"), "marlin-openapi#asyncapi");
        }

        if (ui) {
            byte[] css = asset("swagger-ui.css");
            byte[] js = asset("swagger-ui-bundle.js");
            String html = """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>API docs · Black Marlin</title>
                  <link rel="stylesheet" href="%1$s/swagger-ui.css">
                </head>
                <body>
                  <div id="swagger-ui"></div>
                  <script src="%1$s/swagger-ui-bundle.js"></script>
                  <script>window.ui = SwaggerUIBundle({ url: "%2$s", dom_id: "#swagger-ui", persistAuthorization: true });</script>
                </body>
                </html>
                """.formatted(uiPath, specPath);
            app.internalRoute(HttpMethod.GET, uiPath, ctx -> ctx.html(html), "marlin-openapi#ui");
            app.startupLink("docs", uiPath);
            app.internalRoute(HttpMethod.GET, uiPath + "/swagger-ui.css", ctx -> {
                ctx.header("Cache-Control", "public, max-age=86400");
                ctx.bytes(css, "text/css; charset=utf-8");
            }, "marlin-openapi#css");
            app.internalRoute(HttpMethod.GET, uiPath + "/swagger-ui-bundle.js", ctx -> {
                ctx.header("Cache-Control", "public, max-age=86400");
                ctx.bytes(js, "text/javascript; charset=utf-8");
            }, "marlin-openapi#js");
        }
    }

    private static byte[] asset(String name) {
        try (InputStream in = OpenApiFeature.class.getClassLoader().getResourceAsStream(ASSETS + name)) {
            if (in == null) {
                throw new IllegalStateException("Swagger UI asset " + name + " is missing from marlin-openapi.");
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The spec, built once on first use. Building twice under a race is harmless. */
    private static final class LazySpec {
        private final MarlinApp app;
        private volatile byte[] built;

        LazySpec(MarlinApp app) {
            this.app = app;
        }

        byte[] get() {
            byte[] b = built;
            if (b == null) {
                b = SpecBuilder.build(app).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                built = b;
            }
            return b;
        }
    }
}
