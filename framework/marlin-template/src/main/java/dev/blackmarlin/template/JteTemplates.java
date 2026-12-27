package dev.blackmarlin.template;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import gg.jte.ContentType;
import gg.jte.TemplateEngine;
import gg.jte.TemplateNotFoundException;
import gg.jte.output.StringOutput;
import gg.jte.resolve.DirectoryCodeResolver;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * jte templates: {@code orders/list} is {@code src/main/jte/orders/list.jte}, whose
 * {@code @param} lines declare the values it takes, with their Java types.
 *
 * <ul>
 *   <li>Built apps use the templates the jte Gradle plugin compiled to Java with the app, so a
 *       template that calls a missing method or takes a wrong type fails the build.</li>
 *   <li>With {@code reload} (on in the dev profile), templates are compiled from the source folder
 *       when they change, so edits show on refresh.</li>
 * </ul>
 * Output is HTML-escaped according to where each value appears; {@code $unsafe{...}} writes raw
 * HTML.
 *
 * <p>Settings, under {@code marlin.template}: {@code reload} (default: on in the dev profile),
 * {@code source-dir} (default {@code src/main/jte}) and {@code class-dir}, where reloaded
 * templates are compiled (default {@code build/jte-classes}).
 */
public final class JteTemplates implements Templates {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.template");

    private final TemplateEngine engine;
    private final Path sourceDir;

    private JteTemplates(TemplateEngine engine, Path sourceDir) {
        this.engine = engine;
        this.sourceDir = sourceDir;
    }

    /** The templates compiled with the app by the jte Gradle plugin. */
    public static JteTemplates precompiled() {
        return new JteTemplates(TemplateEngine.createPrecompiled(ContentType.Html), null);
    }

    /**
     * Templates compiled from {@code sourceDir} when they change, into {@code classDir}.
     *
     * @param sourceDir the folder of {@code .jte} files
     * @param classDir  where their compiled classes go
     * @return the templates
     */
    public static JteTemplates reloading(Path sourceDir, Path classDir) {
        TemplateEngine engine = TemplateEngine.create(new DirectoryCodeResolver(sourceDir), classDir, ContentType.Html,
            JteTemplates.class.getClassLoader());
        return new JteTemplates(engine, sourceDir);
    }

    /** The templates configured under {@code marlin.template}. */
    public static JteTemplates fromConfig(Config config) {
        Path source = Path.of(config.getString("marlin.template.source-dir", "src/main/jte"));
        Path classes = Path.of(config.getString("marlin.template.class-dir", "build/jte-classes"));
        boolean explicit = config.get("marlin.template.reload").isPresent();
        boolean reload = config.getBoolean("marlin.template.reload", config.hasProfile("dev"));
        if (!reload) {
            return precompiled();
        }
        if (!Files.isDirectory(source)) {
            if (explicit) {
                throw new ConfigException("marlin.template.reload is true, but " + source.toAbsolutePath() + " doesn't exist. Run"
                    + " the app from the project folder, set marlin.template.source-dir, or turn reload off.");
            }
            LOG.log(System.Logger.Level.INFO, "No " + source + " here: using the templates compiled with the app");
            return precompiled();
        }
        return reloading(source, classes);
    }

    @Override
    public String engine() {
        return "jte";
    }

    @Override
    public String render(String template, Map<String, ?> model) {
        String name = Templates.checkName(template) + ".jte";
        StringOutput output = new StringOutput();
        try {
            engine.render(name, new HashMap<>(model), output);
        } catch (TemplateNotFoundException e) {
            throw new TemplateException("No template '" + template + "': create " + (sourceDir == null ? "src/main/jte" : sourceDir)
                + "/" + name + ", or fix the name. Built apps use the templates the jte Gradle plugin compiled; rebuild after"
                + " adding one.", e);
        } catch (gg.jte.TemplateException | ClassCastException e) {
            throw new TemplateException("Cannot render '" + template + "': " + explain(name, model, e), e);
        }
        return output.toString();
    }

    /** Why a render failed: a model value the template's @param lines can't take, else jte's message and its cause. */
    private String explain(String name, Map<String, ?> model, RuntimeException e) {
        Map<String, Class<?>> params;
        try {
            params = engine.getParamInfo(name);
        } catch (RuntimeException unreadable) {
            params = Map.of();
        }
        for (Map.Entry<String, Class<?>> param : params.entrySet()) {
            String key = param.getKey();
            Class<?> type = param.getValue();
            Object value = model.get(key);
            String declared = name + " declares @param " + type.getSimpleName() + " " + key;
            if (value == null && type.isPrimitive()) {
                return "the model has no " + key + ", and " + declared + ". Add .with(\"" + key + "\", ...) to the View.";
            }
            if (value != null && !MethodType.methodType(type).wrap().returnType().isInstance(value)) {
                return key + " is a " + value.getClass().getSimpleName() + ", but " + declared + ". Pass a "
                    + type.getSimpleName() + ", or change the @param.";
            }
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return e.getMessage() + (root == e || root.getMessage() == null ? ""
            : " (" + root.getClass().getSimpleName() + ": " + root.getMessage() + ")");
    }

    @Override
    public boolean exists(String template) {
        return engine.hasTemplate(Templates.checkName(template) + ".jte");
    }
}
