package dev.blackmarlin.processor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Generates {@code <Interface>_Client} for each {@code @HttpClient} interface: one method per
 * call, each a few lines on marlin-client's {@code Http}. The wiring creates it from
 * {@code marlin.clients.<name>.*} in place of the interface.
 */
final class HttpClientGenerator {

    static final String HTTP_CLIENT = "dev.blackmarlin.client.HttpClient";
    static final String CONFIG = "dev.blackmarlin.core.config.Config";
    private static final String A = "dev.blackmarlin.annotations.";
    private static final String HTTP = "dev.blackmarlin.client.Http";
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^/{}]+)}");
    private static final Map<String, String> METHODS = new LinkedHashMap<>();

    static {
        METHODS.put(A + "Get", "get");
        METHODS.put(A + "Post", "post");
        METHODS.put(A + "Put", "put");
        METHODS.put(A + "Patch", "patch");
        METHODS.put(A + "Delete", "delete");
    }

    /** What the wiring needs to create the implementation. */
    record Result(String implName, String clientName) {
    }

    private final ProcessingEnvironment env;
    private final Map<String, Optional<Result>> done = new HashMap<>();
    // Each client for marlin-metadata.json, by interface, and the types its calls send and read.
    private final Map<String, String> metadata = new java.util.TreeMap<>();
    private final List<TypeMirror> schemaTypes = new ArrayList<>();

    HttpClientGenerator(ProcessingEnvironment env) {
        this.env = env;
    }

    /** The clients, as JSON objects for the metadata's {@code clients} list. */
    List<String> metadata() {
        return List.copyOf(metadata.values());
    }

    /** Bodies and results the clients use: their records go in the metadata's schemas. */
    List<TypeMirror> schemaTypes() {
        return List.copyOf(schemaTypes);
    }

    static boolean applies(TypeElement type) {
        return annotation(type, HTTP_CLIENT) != null;
    }

    /** Checks the interface and writes its implementation once; empty after reporting errors. */
    Optional<Result> ensure(TypeElement type, BiConsumer<Element, String> fail) {
        return done.computeIfAbsent(type.getQualifiedName().toString(), k -> generate(type, fail));
    }

    private Optional<Result> generate(TypeElement type, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        if (type.getKind() != ElementKind.INTERFACE) {
            fail.accept(type, "@HttpClient goes on an interface; Black Marlin writes the class. Make " + simple + " an interface.");
            return Optional.empty();
        }
        if (!type.getTypeParameters().isEmpty()) {
            fail.accept(type, "HTTP client " + simple + " can't have type parameters: each method names the type it returns.");
            return Optional.empty();
        }
        String name = stringValue(annotation(type, HTTP_CLIENT), "value");
        if (!NAME.matcher(name).matches()) {
            fail.accept(type, "@HttpClient(\"" + name + "\") on " + simple + " needs a lower-case name such as @HttpClient(\"github\")"
                + " or @HttpClient(\"payments-api\"): its settings are read from marlin.clients.<name>.");
            return Optional.empty();
        }
        List<String> methods = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        boolean ok = true;
        for (Element member : env.getElementUtils().getAllMembers(type)) {
            if (member.getKind() != ElementKind.METHOD || !member.getModifiers().contains(Modifier.ABSTRACT)
                || !(member.getEnclosingElement() instanceof TypeElement owner) || owner.getKind() != ElementKind.INTERFACE) {
                continue;
            }
            String code = method(type, (ExecutableElement) member, fail, calls);
            if (code == null) {
                ok = false;
            } else {
                methods.add(code);
            }
        }
        if (!ok) {
            return Optional.empty();
        }
        String impl = implName(type);
        write(type, impl, render(type, name, impl, methods));
        metadata.put(type.getQualifiedName().toString(), "{\"name\":" + RepositoryGenerator.q(name) + ",\"interface\":"
            + RepositoryGenerator.q(type.getQualifiedName().toString()) + ",\"calls\":[" + String.join(",", calls) + "]}");
        return Optional.of(new Result(impl, name));
    }

    /** One method's implementation, or null after reporting what's wrong. */
    private String method(TypeElement type, ExecutableElement m, BiConsumer<Element, String> fail, List<String> calls) {
        String where = type.getSimpleName() + "." + m.getSimpleName();
        if (!m.getTypeParameters().isEmpty()) {
            fail.accept(m, where + " can't have type parameters: name the type the service sends, such as Repo or List<Repo>.");
            return null;
        }
        List<String> verbs = new ArrayList<>();
        String path = null;
        for (var e : METHODS.entrySet()) {
            AnnotationMirror mirror = annotation(m, e.getKey());
            if (mirror != null) {
                verbs.add(e.getValue());
                path = stringValue(mirror, "value");
            }
        }
        if (verbs.isEmpty()) {
            fail.accept(m, where + " has no @Get, @Post, @Put, @Patch or @Delete, so Black Marlin doesn't know what to call."
                + " Add one with the path, such as @Get(\"/repos/{owner}/{repo}\"), or make it a default method.");
            return null;
        }
        if (verbs.size() > 1) {
            fail.accept(m, where + " has more than one of @Get, @Post, @Put, @Patch and @Delete. Keep one.");
            return null;
        }
        String verb = verbs.getFirst();
        Set<String> placeholders = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(path);
        while (matcher.find()) {
            placeholders.add(matcher.group(1));
        }
        List<String> steps = new ArrayList<>();
        List<String> sent = new ArrayList<>();
        String bodyType = null;
        Set<String> filled = new LinkedHashSet<>();
        boolean body = false;
        boolean ok = true;
        for (VariableElement p : m.getParameters()) {
            String param = p.getSimpleName().toString();
            AnnotationMirror pathParam = annotation(p, A + "Param");
            AnnotationMirror query = annotation(p, A + "Query");
            AnnotationMirror header = annotation(p, A + "Header");
            AnnotationMirror bodyParam = annotation(p, A + "Body");
            int kinds = (pathParam != null ? 1 : 0) + (query != null ? 1 : 0) + (header != null ? 1 : 0) + (bodyParam != null ? 1 : 0);
            if (kinds == 0) {
                fail.accept(p, "Parameter " + param + " of " + where + " has no @Param, @Query, @Header or @Body, so Black Marlin"
                    + " doesn't know where to send it. Add one: " + (placeholders.contains(param)
                        ? "@Param fills {" + param + "} in the path."
                        : "@Query(\"" + param + "\") sends it as ?" + param + "=..., @Header as a header, @Body as the JSON body."));
                ok = false;
                continue;
            }
            if (kinds > 1) {
                fail.accept(p, "Parameter " + param + " of " + where + " has more than one of @Param, @Query, @Header and @Body. Keep one.");
                ok = false;
                continue;
            }
            if (pathParam != null) {
                String key = or(stringValue(pathParam, "value"), param);
                if (!placeholders.contains(key)) {
                    fail.accept(p, "@Param " + key + " on " + where + " has no {" + key + "} in the path \"" + path + "\". Add {"
                        + key + "} to the path" + (placeholders.isEmpty() ? "" : ", or name one of " + braces(placeholders)) + ".");
                    ok = false;
                    continue;
                }
                if (!filled.add(key)) {
                    fail.accept(p, where + " fills {" + key + "} twice. Keep one @Param for it.");
                    ok = false;
                    continue;
                }
                steps.add(".path(" + RepositoryGenerator.q(key) + ", " + param + ")");
                sent.add(param(key, "path", p.asType()));
            } else if (query != null) {
                steps.add(".query(" + RepositoryGenerator.q(or(stringValue(query, "value"), param)) + ", " + param + ")");
                sent.add(param(or(stringValue(query, "value"), param), "query", p.asType()));
            } else if (header != null) {
                steps.add(".header(" + RepositoryGenerator.q(or(stringValue(header, "value"), param)) + ", " + param + ")");
                sent.add(param(or(stringValue(header, "value"), param), "header", p.asType()));
            } else {
                if (body) {
                    fail.accept(p, where + " has two @Body parameters. A call sends one body: put the fields in one record.");
                    ok = false;
                    continue;
                }
                if (verb.equals("get")) {
                    fail.accept(p, where + " is a @Get with a @Body. GET requests don't carry a body: send it as @Query"
                        + " parameters, or use @Post.");
                    ok = false;
                    continue;
                }
                body = true;
                steps.add(".body(" + param + ")");
                bodyType = p.asType().toString();
                schemaTypes.add(p.asType());
            }
        }
        for (String placeholder : placeholders) {
            if (!filled.contains(placeholder) && ok) {
                fail.accept(m, where + " calls \"" + path + "\", but no parameter fills {" + placeholder + "}. Add `@Param String "
                    + placeholder + "`, or @Param(\"" + placeholder + "\") on the parameter that holds it.");
                ok = false;
            }
        }
        if (!ok) {
            return null;
        }
        schemaTypes.add(m.getReturnType());
        calls.add("{\"name\":" + RepositoryGenerator.q(m.getSimpleName().toString()) + ",\"method\":"
            + RepositoryGenerator.q(verb.toUpperCase(java.util.Locale.ROOT)) + ",\"path\":" + RepositoryGenerator.q(path)
            + ",\"params\":[" + String.join(",", sent) + "],\"body\":" + (bodyType == null ? "null" : RepositoryGenerator.q(bodyType))
            + ",\"returns\":" + RepositoryGenerator.q(m.getReturnType().toString()) + "}");
        String call = "http." + verb + "(" + RepositoryGenerator.q(path) + ")" + String.join("", steps.stream().map(s -> "\n            " + s).toList());
        String result = finish(m.getReturnType(), call, m, where, fail);
        if (result == null) {
            return null;
        }
        StringBuilder s = new StringBuilder();
        s.append("    @Override\n    public ").append(m.getReturnType()).append(' ').append(m.getSimpleName()).append('(');
        List<String> params = new ArrayList<>();
        List<? extends VariableElement> ps = m.getParameters();
        for (int i = 0; i < ps.size(); i++) {
            TypeMirror t = ps.get(i).asType();
            String shown = m.isVarArgs() && i == ps.size() - 1 && t instanceof ArrayType array ? array.getComponentType() + "..." : t.toString();
            params.add(shown + " " + ps.get(i).getSimpleName());
        }
        s.append(String.join(", ", params)).append(')');
        if (!m.getThrownTypes().isEmpty()) {
            s.append(" throws ").append(String.join(", ", m.getThrownTypes().stream().map(TypeMirror::toString).toList()));
        }
        s.append(" {\n        ").append(result).append("\n    }\n");
        return s.toString();
    }

    private static String param(String name, String in, TypeMirror type) {
        return "{\"name\":" + RepositoryGenerator.q(name) + ",\"in\":" + RepositoryGenerator.q(in) + ",\"type\":"
            + RepositoryGenerator.q(type.toString()) + "}";
    }

    /** The statement that sends the call and returns what {@code type} asks for. */
    private String finish(TypeMirror type, String call, ExecutableElement m, String where, BiConsumer<Element, String> fail) {
        if (type.getKind() == TypeKind.VOID) {
            return call + "\n            .send();";
        }
        String expression = expression(type, call, m, where, fail);
        return expression == null ? null : "return " + expression + ";";
    }

    private String expression(TypeMirror type, String call, ExecutableElement m, String where, BiConsumer<Element, String> fail) {
        if (type.getKind() == TypeKind.TYPEVAR || type.getKind() == TypeKind.WILDCARD) {
            fail.accept(m, where + " returns " + type + ", which Black Marlin can't decode. Name a concrete type.");
            return null;
        }
        String erased = env.getTypeUtils().erasure(type).toString();
        List<? extends TypeMirror> args = type instanceof DeclaredType d ? d.getTypeArguments() : List.of();
        return switch (erased) {
            case "java.lang.String" -> call + "\n            .text()";
            case "java.io.InputStream" -> call + "\n            .stream()";
            case "dev.blackmarlin.client.Response" -> call + "\n            .send()";
            case "java.util.Optional" -> {
                if (args.isEmpty() || args.getFirst().getKind() == TypeKind.WILDCARD) {
                    fail.accept(m, where + " returns a raw Optional. Name what's inside, such as Optional<Repo>.");
                    yield null;
                }
                yield call + "\n            .optional(" + ref(args.getFirst()) + ")";
            }
            case "dev.blackmarlin.core.async.Promise" -> {
                if (args.isEmpty() || args.getFirst().getKind() == TypeKind.WILDCARD) {
                    fail.accept(m, where + " returns a raw Promise. Name what it resolves to, such as Promise<Repo> or Promise<Void>.");
                    yield null;
                }
                TypeMirror inner = args.getFirst();
                if (inner.toString().equals("java.lang.Void")) {
                    yield "dev.blackmarlin.core.async.Async.async(() -> {\n            " + call.replace("\n", "\n    ")
                        + "\n                .send();\n            return null;\n        })";
                }
                String sent = expression(inner, call, m, where, fail);
                yield sent == null ? null : "dev.blackmarlin.core.async.Async.async(() -> " + sent.replace("\n", "\n    ") + ")";
            }
            default -> type instanceof ArrayType array && array.getComponentType().getKind() == TypeKind.BYTE
                ? call + "\n            .bytes()"
                : call + "\n            .json(" + ref(type) + ")";
        };
    }

    /** A class literal, or a TypeReference for a generic type. */
    private String ref(TypeMirror type) {
        boolean generic = type instanceof DeclaredType d && !d.getTypeArguments().isEmpty()
            || type instanceof ArrayType a && a.getComponentType() instanceof DeclaredType c && !c.getTypeArguments().isEmpty();
        if (generic) {
            return "new tools.jackson.core.type.TypeReference<" + type + ">() {}";
        }
        return env.getTypeUtils().erasure(type) + ".class";
    }

    // ---------------------------------------------------------------- rendering

    private String render(TypeElement type, String name, String impl, List<String> methods) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String implSimple = impl.substring(impl.lastIndexOf('.') + 1);
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n * Calls the ").append(name).append(" service for ").append(type.getSimpleName())
            .append(", through marlin-client's Http. Settings: marlin.clients.").append(name).append(".*.\n");
        s.append(" * Don't edit this file: change ").append(type.getSimpleName()).append(" and rebuild.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(implSimple).append(" implements ").append(type.getQualifiedName())
            .append(", dev.blackmarlin.core.metrics.MetricsSource {\n\n");
        s.append("    private final ").append(HTTP).append(" http;\n\n");
        s.append("    /** Calls through {@code http}, for tests or a client built by hand. */\n");
        s.append("    public ").append(implSimple).append("(").append(HTTP).append(" http) {\n        this.http = http;\n    }\n\n");
        s.append("    /** Calls the service marlin.clients.").append(name).append(" names: its url, urls or service. */\n");
        s.append("    public ").append(implSimple).append("(").append(CONFIG).append(" config) {\n        this(").append(HTTP)
            .append(".fromConfig(config, ").append(RepositoryGenerator.q(name)).append("));\n    }\n\n");
        s.append("    /** Times this client's calls in http.client.requests. */\n");
        s.append("    @Override\n    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {\n")
            .append("        http.registerMetrics(metrics);\n    }\n");
        for (String method : methods) {
            s.append('\n').append(method);
        }
        s.append("}\n");
        return s.toString();
    }

    /** {@code Outer.Inner} becomes {@code Outer_Inner_Client}. */
    private String implName(TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String binary = type.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_Client";
    }

    private void write(TypeElement type, String impl, String source) {
        try {
            var file = env.getFiler().createSourceFile(impl, type);
            try (java.io.Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + impl + ": " + e.getMessage(), type);
        }
    }

    private static String braces(Set<String> names) {
        return String.join(", ", names.stream().map(n -> "{" + n + "}").toList());
    }

    private static String or(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static AnnotationMirror annotation(Element element, String type) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(type)) {
                return mirror;
            }
        }
        return null;
    }

    private String stringValue(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return String.valueOf(entry.getValue().getValue());
            }
        }
        return "";
    }
}
