package dev.blackmarlin.template;

import com.github.jknack.handlebars.Context;
import com.github.jknack.handlebars.Handlebars;
import com.github.jknack.handlebars.HandlebarsException;
import com.github.jknack.handlebars.Template;
import com.github.jknack.handlebars.ValueResolver;
import com.github.jknack.handlebars.cache.ConcurrentMapTemplateCache;
import com.github.jknack.handlebars.context.FieldValueResolver;
import com.github.jknack.handlebars.context.JavaBeanValueResolver;
import com.github.jknack.handlebars.context.MapValueResolver;
import com.github.jknack.handlebars.context.MethodValueResolver;
import com.github.jknack.handlebars.helper.ConditionalHelpers;
import com.github.jknack.handlebars.io.ClassPathTemplateLoader;
import com.github.jknack.handlebars.io.FileTemplateLoader;
import com.github.jknack.handlebars.io.TemplateLoader;
import dev.blackmarlin.core.config.Config;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Handlebars templates: {@code orders/list} is {@code templates/orders/list.hbs} on the classpath
 * ({@code src/main/resources/templates}). {@code {{name}}} is HTML-escaped, {@code {{{name}}}} is
 * raw, {@code {{> partial}}} includes another template, and {@code eq}, {@code gt} and the other
 * comparison helpers are registered. Values are read from maps, record components, getters and
 * public fields.
 *
 * <p>Settings, under {@code marlin.template}: {@code reload} (default: on in the dev profile) and
 * {@code source-dir} (default {@code src/main/resources/templates}), which reload reads.
 */
public final class HandlebarsTemplates implements Templates {

    private static final String SUFFIX = ".hbs";
    private static final ValueResolver[] RESOLVERS = {
        MapValueResolver.INSTANCE, JavaBeanValueResolver.INSTANCE, MethodValueResolver.INSTANCE, FieldValueResolver.INSTANCE};

    private final Handlebars handlebars;
    private final String where;

    private HandlebarsTemplates(Handlebars handlebars, String where) {
        this.handlebars = handlebars;
        this.where = where;
    }

    /** The templates configured under {@code marlin.template}. */
    public static HandlebarsTemplates fromConfig(Config config) {
        return fromConfig(config, handlebars -> { });
    }

    /**
     * The templates configured under {@code marlin.template}, with your own helpers:
     *
     * <pre>{@code
     * HandlebarsTemplates.fromConfig(config, h -> h.registerHelper("money", (Money m, Options o) -> m.format()));
     * }</pre>
     *
     * @param config    the app's config
     * @param customize registers helpers and changes other settings
     * @return the templates
     */
    public static HandlebarsTemplates fromConfig(Config config, Consumer<Handlebars> customize) {
        Path source = Path.of(config.getString("marlin.template.source-dir", "src/main/resources/templates"));
        boolean reload = config.getBoolean("marlin.template.reload", config.hasProfile("dev")) && Files.isDirectory(source);
        TemplateLoader loader = reload
            ? new FileTemplateLoader(source.toFile(), SUFFIX)
            : new ClassPathTemplateLoader("/templates", SUFFIX);
        Handlebars handlebars = new Handlebars(loader);
        if (!reload) {
            handlebars = handlebars.with(new ConcurrentMapTemplateCache());
        }
        handlebars.registerHelpers(ConditionalHelpers.class);
        customize.accept(handlebars);
        return new HandlebarsTemplates(handlebars, reload ? source.toString() : "src/main/resources/templates");
    }

    @Override
    public String engine() {
        return "handlebars";
    }

    @Override
    public String render(String template, Map<String, ?> model) {
        Templates.checkName(template);
        Template compiled;
        try {
            compiled = handlebars.compile(template);
        } catch (FileNotFoundException e) {
            throw new TemplateException("No template '" + template + "': create " + where + "/" + template + SUFFIX
                + ", or fix the name.", e);
        } catch (IOException | HandlebarsException e) {
            throw new TemplateException("Cannot compile '" + template + "': " + e.getMessage(), e);
        }
        Context context = Context.newBuilder(model).resolver(RESOLVERS).build();
        try {
            return compiled.apply(context);
        } catch (IOException | HandlebarsException e) {
            throw new TemplateException("Cannot render '" + template + "': " + e.getMessage(), e);
        } finally {
            context.destroy();
        }
    }

    @Override
    public boolean exists(String template) {
        try {
            handlebars.getLoader().sourceAt(Templates.checkName(template));
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
