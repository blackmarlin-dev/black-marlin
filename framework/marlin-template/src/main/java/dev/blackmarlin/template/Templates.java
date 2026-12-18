package dev.blackmarlin.template;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.spi.ViewRenderer;
import java.util.Map;

/**
 * Renders templates by name: the pages routes return as {@link dev.blackmarlin.core.http.View}s,
 * and text such as emails.
 *
 * <pre>{@code
 * @Provides
 * static Templates templates(Config config) {
 *     return Templates.fromConfig(config);
 * }
 * }</pre>
 *
 * <p>Two engines, chosen with {@code marlin.template.engine}:
 * <ul>
 *   <li>{@code jte} (default): {@code .jte} templates in {@code src/main/jte}, with typed
 *       parameters, compiled to Java at build time so a mistake fails the build.</li>
 *   <li>{@code handlebars}: {@code .hbs} templates in {@code src/main/resources/templates}, with
 *       {@code {{name}}} placeholders, for teams that know Mustache or Handlebars.</li>
 * </ul>
 * Both escape HTML by default. In the dev profile templates are read from the source folder on
 * each render, so edits show on refresh.
 */
public interface Templates extends ViewRenderer {

    /** The engine's name: {@code jte} or {@code handlebars}. */
    String engine();

    /**
     * Renders a template.
     *
     * @param template the template's path without its extension, such as {@code orders/list}
     * @param model    the values it reads, by name
     * @return the output
     * @throws TemplateException when it's missing or fails to render
     */
    @Override
    String render(String template, Map<String, ?> model);

    /** Whether there's a template named {@code template}. */
    boolean exists(String template);

    /**
     * The engine configured under {@code marlin.template}.
     *
     * @param config the app's config
     * @return the templates
     */
    static Templates fromConfig(Config config) {
        String engine = config.getString("marlin.template.engine", "jte");
        try {
            return switch (engine) {
                case "jte" -> JteTemplates.fromConfig(config);
                case "handlebars" -> HandlebarsTemplates.fromConfig(config);
                default -> throw new ConfigException("Config key 'marlin.template.engine' is '" + engine + "'. Use jte or handlebars.");
            };
        } catch (NoClassDefFoundError e) {
            boolean jte = engine.equals("jte");
            throw new ConfigException("marlin.template.engine is " + engine + ", but " + (jte ? "jte" : "Handlebars") + " isn't on"
                + " the classpath. Add implementation(\"" + (jte ? "gg.jte:jte" : "com.github.jknack:handlebars") + ":<version>\")"
                + " to build.gradle.kts, or run `marlin add " + (jte ? "template" : "handlebars") + "`.", e);
        }
    }

    /** Fails for names that aren't paths under the templates folder. */
    static String checkName(String template) {
        if (template == null || template.isBlank() || template.startsWith("/") || template.contains("..") || template.contains("\\")) {
            throw new IllegalArgumentException("A template name is a path under the templates folder without its extension,"
                + " such as orders/list, not '" + template + "'.");
        }
        return template;
    }
}
