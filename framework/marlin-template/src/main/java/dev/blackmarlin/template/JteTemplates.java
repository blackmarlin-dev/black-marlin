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
import java.io.IOException;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 *
 * <p>With reload, a model that leaves out a {@code @param} without a default is logged once per
 * template and name: jte renders the missing value as nothing, and can't tell it from a
 * {@code null}.
 */
public final class JteTemplates implements Templates {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.template");

    /** {@code @param Type name}, with an optional {@code = default}. */
    private static final Pattern PARAM = Pattern.compile("^\\s*@param\\s+(.+?)\\s+(\\w+)\\s*(=.*)?$");

    private final TemplateEngine engine;
    private final Path sourceDir;
    /** With reload: each template's @param lines without a default, as read at a file time. */
    private final Map<String, Map.Entry<FileTime, List<String[]>>> required = new ConcurrentHashMap<>();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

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
        if (sourceDir != null) {
            missing(name, model).forEach(message -> LOG.log(System.Logger.Level.WARNING, message));
        }
        return output.toString();
    }

    /**
     * With reload, a message for each {@code @param} of {@code name} without a default that
     * {@code model} has no key for, and that hasn't been reported before.
     */
    List<String> missing(String name, Map<String, ?> model) {
        List<String> messages = new ArrayList<>();
        for (String[] param : required(name)) {
            String type = param[0];
            String key = param[1];
            if (!model.containsKey(key) && warned.add(name + "#" + key)) {
                messages.add(name + " declares @param " + type + " " + key + ", but the model has no " + key
                    + ", so it renders as nothing. Add .with(\"" + key + "\", ...) to the View, or give it a default: @param "
                    + type + " " + key + " = " + (type.equals("String") ? "\"\"" : "null") + ".");
            }
        }
        return messages;
    }

    /** {@code name}'s @param lines without a default, as {type, name}; reread when the file changes. */
    private List<String[]> required(String name) {
        Path file = sourceDir.resolve(name);
        try {
            FileTime time = Files.getLastModifiedTime(file);
            var known = required.get(name);
            if (known != null && known.getKey().equals(time)) {
                return known.getValue();
            }
            List<String[]> params = new ArrayList<>();
            for (String line : Files.readAllLines(file)) {
                Matcher m = PARAM.matcher(line);
                // jte's own types, such as gg.jte.Content, come from @template calls, not the View.
                if (m.matches() && m.group(3) == null && !m.group(1).startsWith("gg.jte.")) {
                    params.add(new String[] {m.group(1), m.group(2)});
                }
            }
            required.put(name, Map.entry(time, params));
            return params;
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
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
