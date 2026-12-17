package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

/**
 * Turns {@code @Module} classes into readable wiring at compile time.
 *
 * <p>For each module it checks the graph (missing providers, unexported dependencies, cycles,
 * route parameters) and writes {@code <Module>_Wiring.java}. At the end it writes
 * {@code META-INF/marlin/marlin-metadata.json}, which the CLI, the Dev UI and OpenAPI read, and
 * registers each wiring with {@link java.util.ServiceLoader}.
 */
@SupportedAnnotationTypes({"dev.blackmarlin.annotations.Module", "dev.blackmarlin.annotations.Controller"})
public final class MarlinProcessor extends AbstractProcessor {

    static final String VERSION = "0.1.0";
    private static final String A = "dev.blackmarlin.annotations.";
    private static final String CONTEXT = "dev.blackmarlin.core.http.Context";
    private static final String GUARD = "dev.blackmarlin.core.http.Guard";
    private static final Set<String> CORE_TYPES = Set.of(
        "dev.blackmarlin.core.config.Config",
        "dev.blackmarlin.core.MarlinApp",
        "dev.blackmarlin.core.inject.Container");
    private static final Map<String, String> HTTP_ANNOTATIONS = new LinkedHashMap<>();

    static {
        HTTP_ANNOTATIONS.put(A + "Get", "GET");
        HTTP_ANNOTATIONS.put(A + "Post", "POST");
        HTTP_ANNOTATIONS.put(A + "Put", "PUT");
        HTTP_ANNOTATIONS.put(A + "Patch", "PATCH");
        HTTP_ANNOTATIONS.put(A + "Delete", "DELETE");
    }

    private static final Pattern PATH_PARAM = Pattern.compile("\\{([A-Za-z0-9_]+)}");

    private final List<String> wirings = new ArrayList<>();
    private final List<String> moduleJson = new ArrayList<>();
    private final List<String> routeJson = new ArrayList<>();
    private final Map<String, String> schemaJson = new TreeMap<>();
    private final Set<String> listedControllers = new HashSet<>();
    private final Map<String, Element> seenControllers = new LinkedHashMap<>();
    private boolean finished;

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        TypeElement moduleAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Module");
        if (moduleAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(moduleAnnotation)) {
                if (element.getKind() != ElementKind.CLASS || !(element instanceof TypeElement type)) {
                    error(element, "@Module goes on a class. Move it to a final class, for example `public final class UsersModule {}`.");
                    continue;
                }
                new ModuleGenerator(type).generate();
            }
        }
        TypeElement controllerAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Controller");
        if (controllerAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(controllerAnnotation)) {
                seenControllers.put(qualified(element), element);
            }
        }
        if (round.processingOver()) {
            // Checked last so every module has been seen.
            seenControllers.forEach((name, element) -> {
                if (!listedControllers.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + " is a @Controller but no @Module lists it in controllers, so its"
                            + " routes won't be served.", element);
                }
            });
        }
        if (round.processingOver() && !finished) {
            finished = true;
            writeResources();
        }
        return false;
    }

    // ------------------------------------------------------------------ one module

    private record Node(String type, String var, Element origin, List<String> deps, String factory) {
    }

    private final class ModuleGenerator {
        private final TypeElement module;
        private final String pkg;
        private final String wiringName;
        private boolean ok = true;
        // Generated code names types by their qualified names, and a local variable shadows a
        // package of the same name (a variable `app` hides package `app`). Locals are therefore
        // chosen to avoid the first segment of every package this module refers to.
        private final Set<String> packageRoots = new HashSet<>();
        private String containerVar = "c";
        private String appVar = "app";
        private String ctxVar = "ctx";
        private String resultVar = "result";

        ModuleGenerator(TypeElement module) {
            this.module = module;
            this.pkg = processingEnv.getElementUtils().getPackageOf(module).getQualifiedName().toString();
            this.wiringName = module.getSimpleName() + "_Wiring";
        }

        void generate() {
            if (module.getEnclosingElement().getKind() != ElementKind.PACKAGE) {
                error(module, "@Module classes must be top-level classes. Move " + module.getSimpleName() + " into its own file.");
                return;
            }
            AnnotationMirror annotation = annotation(module, A + "Module");
            List<TypeElement> imports = classes(annotation, "imports");
            List<TypeElement> providers = classes(annotation, "providers");
            List<TypeElement> controllers = classes(annotation, "controllers");
            List<TypeElement> exports = classes(annotation, "exports");
            controllers.forEach(c -> listedControllers.add(c.getQualifiedName().toString()));
            chooseLocalNames(List.of(imports, providers, controllers, exports));

            Set<String> external = new LinkedHashSet<>();
            for (TypeElement imported : imports) {
                AnnotationMirror importedModule = annotation(imported, A + "Module");
                if (importedModule == null) {
                    fail(module, imported.getSimpleName() + " is listed in imports but isn't a @Module. Annotate it with @Module, or import"
                        + " the module that provides it instead.");
                    continue;
                }
                classes(importedModule, "exports").forEach(t -> external.add(t.getQualifiedName().toString()));
            }

            Map<String, Node> provided = new LinkedHashMap<>();
            Set<String> usedVars = new HashSet<>(packageRoots);
            usedVars.addAll(List.of(containerVar, appVar, ctxVar, resultVar));
            for (TypeElement provider : providers) {
                addNode(provided, classNode(provider, usedVars, "providers"));
            }
            for (Element member : module.getEnclosedElements()) {
                if (member instanceof ExecutableElement method && annotation(method, A + "Provides") != null) {
                    addNode(provided, providesNode(method, usedVars));
                }
            }
            Map<String, Node> controllerNodes = new LinkedHashMap<>();
            for (TypeElement controller : controllers) {
                if (annotation(controller, A + "Controller") == null) {
                    fail(module, controller.getSimpleName() + " is listed in controllers but has no @Controller annotation. Add"
                        + " @Controller(\"/path\") to it, or move it to providers.");
                }
                Node node = classNode(controller, usedVars, "controllers");
                if (node != null) {
                    controllerNodes.put(node.type(), node);
                }
            }

            List<Node> all = new ArrayList<>(provided.values());
            all.addAll(controllerNodes.values());
            for (Node node : all) {
                for (String dep : node.deps()) {
                    if (!provided.containsKey(dep) && !external.contains(dep) && !CORE_TYPES.contains(dep)) {
                        fail(node.origin(), simple(node.type()) + " needs " + simple(dep) + ", but " + module.getSimpleName()
                            + " doesn't provide it and none of its imports export it. Add " + simple(dep)
                            + " to providers, or import a module that exports it.");
                    }
                }
            }
            for (TypeElement export : exports) {
                String type = export.getQualifiedName().toString();
                if (!provided.containsKey(type) && !external.contains(type)) {
                    fail(module, module.getSimpleName() + " exports " + export.getSimpleName()
                        + ", but neither provides it nor imports a module that exports it. Add " + export.getSimpleName()
                        + " to providers, or remove it from exports.");
                }
            }

            List<Node> ordered = order(provided, controllerNodes);
            List<String> routeCode = new ArrayList<>();
            for (TypeElement controller : controllers) {
                Node node = controllerNodes.get(controller.getQualifiedName().toString());
                if (node != null) {
                    routes(controller, node, provided, external, routeCode);
                }
            }
            if (!ok) {
                return;
            }

            writeWiring(imports, ordered, provided, routeCode);
            wirings.add(pkg.isEmpty() ? wiringName : pkg + "." + wiringName);
            moduleJson.add("{\"name\":" + q(module.getSimpleName().toString())
                + ",\"type\":" + q(module.getQualifiedName().toString())
                + ",\"wiring\":" + q((pkg.isEmpty() ? "" : pkg + ".") + wiringName)
                + ",\"imports\":" + qList(imports.stream().map(t -> t.getQualifiedName().toString()).toList())
                + ",\"providers\":" + qList(List.copyOf(provided.keySet()))
                + ",\"controllers\":" + qList(List.copyOf(controllerNodes.keySet()))
                + ",\"exports\":" + qList(exports.stream().map(t -> t.getQualifiedName().toString()).toList())
                + "}");
        }

        private void addNode(Map<String, Node> provided, Node node) {
            if (node == null) {
                return;
            }
            if (provided.containsKey(node.type())) {
                fail(node.origin(), simple(node.type()) + " is provided twice in " + module.getSimpleName() + ". Keep one: list it in"
                    + " providers or return it from a @Provides method, not both.");
                return;
            }
            provided.put(node.type(), node);
        }

        private Node classNode(TypeElement type, Set<String> usedVars, String list) {
            String name = type.getQualifiedName().toString();
            if (type.getKind() != ElementKind.CLASS || type.getModifiers().contains(Modifier.ABSTRACT)) {
                fail(module, type.getSimpleName() + " in " + list + " is an interface or abstract class. Provide it"
                    + " with a @Provides method in " + module.getSimpleName() + ".");
                return null;
            }
            List<ExecutableElement> constructors = new ArrayList<>();
            for (Element member : type.getEnclosedElements()) {
                if (member.getKind() == ElementKind.CONSTRUCTOR && member.getModifiers().contains(Modifier.PUBLIC)) {
                    constructors.add((ExecutableElement) member);
                }
            }
            if (constructors.size() != 1) {
                fail(type, type.getSimpleName() + " has " + constructors.size() + " public constructors. Keep exactly one:"
                    + " Black Marlin injects through it.");
                return null;
            }
            List<String> deps = new ArrayList<>();
            List<String> placeholders = new ArrayList<>();
            for (VariableElement parameter : constructors.getFirst().getParameters()) {
                String dep = dependencyType(parameter);
                if (dep == null) {
                    continue;
                }
                deps.add(dep);
                placeholders.add("%" + dep + "%");
            }
            return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type, deps,
                "new " + name + "(" + String.join(", ", placeholders) + ")");
        }

        private Node providesNode(ExecutableElement method, Set<String> usedVars) {
            if (!method.getModifiers().contains(Modifier.STATIC)) {
                fail(method, "@Provides method " + method.getSimpleName() + " must be static. Add the static modifier.");
                return null;
            }
            if (method.getReturnType().getKind() != TypeKind.DECLARED) {
                fail(method, "@Provides method " + method.getSimpleName() + " must return a class or interface type. Wrap the value"
                    + " in a small provider class.");
                return null;
            }
            String type = erasure(method.getReturnType());
            List<String> deps = new ArrayList<>();
            List<String> placeholders = new ArrayList<>();
            for (VariableElement parameter : method.getParameters()) {
                String dep = dependencyType(parameter);
                if (dep == null) {
                    continue;
                }
                deps.add(dep);
                placeholders.add("%" + dep + "%");
            }
            return new Node(type, uniqueVar(method.getSimpleName().toString(), usedVars, packageRoots), method, deps,
                module.getQualifiedName() + "." + method.getSimpleName() + "(" + String.join(", ", placeholders) + ")");
        }

        private String dependencyType(VariableElement parameter) {
            TypeMirror type = parameter.asType();
            if (type.getKind() != TypeKind.DECLARED) {
                fail(parameter, "Can't inject " + type + " " + parameter.getSimpleName() + ": inject a provider type instead.");
                return null;
            }
            if (!((DeclaredType) type).getTypeArguments().isEmpty()) {
                fail(parameter, "Can't inject the generic type " + type + " yet. Wrap it in a provider class.");
                return null;
            }
            return erasure(type);
        }

        /** Orders providers so each comes after its dependencies; reports cycles. */
        private List<Node> order(Map<String, Node> provided, Map<String, Node> controllers) {
            List<Node> ordered = new ArrayList<>();
            Set<String> done = new HashSet<>();
            List<String> path = new ArrayList<>();
            for (Node node : provided.values()) {
                visit(node, provided, done, path, ordered);
            }
            for (Node node : controllers.values()) {
                visit(node, provided, done, path, ordered);
            }
            return ordered;
        }

        private void visit(Node node, Map<String, Node> provided, Set<String> done, List<String> path, List<Node> ordered) {
            if (done.contains(node.type())) {
                return;
            }
            if (path.contains(node.type())) {
                List<String> cycle = new ArrayList<>(path.subList(path.indexOf(node.type()), path.size()));
                cycle.add(node.type());
                fail(node.origin(), "Dependency cycle: " + String.join(" -> ", cycle.stream().map(MarlinProcessor::simple).toList())
                    + ". Break it by moving shared logic into a third provider.");
                return;
            }
            path.add(node.type());
            for (String dep : node.deps()) {
                Node next = provided.get(dep);
                if (next != null) {
                    visit(next, provided, done, path, ordered);
                }
            }
            path.removeLast();
            if (done.add(node.type())) {
                ordered.add(node);
            }
        }

        private void routes(TypeElement controller, Node node, Map<String, Node> provided, Set<String> external,
                            List<String> code) {
            AnnotationMirror controllerAnnotation = annotation(controller, A + "Controller");
            String basePath = controllerAnnotation == null ? "" : string(controllerAnnotation, "value");
            List<String> classGuards = guards(controller, provided, external);

            for (Element member : controller.getEnclosedElements()) {
                if (!(member instanceof ExecutableElement method)) {
                    continue;
                }
                String httpMethod = null;
                AnnotationMirror mapping = null;
                for (Map.Entry<String, String> e : HTTP_ANNOTATIONS.entrySet()) {
                    AnnotationMirror m = annotation(method, e.getKey());
                    if (m != null) {
                        if (httpMethod != null) {
                            fail(method, method.getSimpleName() + " has more than one HTTP method annotation. Keep one, and add a second"
                                + " method for the other HTTP method.");
                        }
                        httpMethod = e.getValue();
                        mapping = m;
                    }
                }
                if (httpMethod == null) {
                    continue;
                }
                if (!method.getModifiers().contains(Modifier.PUBLIC) || method.getModifiers().contains(Modifier.STATIC)) {
                    fail(method, "Route method " + method.getSimpleName() + " must be public and not static. Make it a public"
                        + " instance method.");
                    continue;
                }
                String path = joinPath(basePath, string(mapping, "value"));
                Set<String> pathParams = new LinkedHashSet<>();
                Matcher matcher = PATH_PARAM.matcher(path);
                while (matcher.find()) {
                    pathParams.add(matcher.group(1));
                }

                List<String> args = new ArrayList<>();
                List<String> paramJson = new ArrayList<>();
                String bodyType = null;
                for (VariableElement parameter : method.getParameters()) {
                    TypeMirror type = parameter.asType();
                    String literal = classLiteral(type);
                    AnnotationMirror param = annotation(parameter, A + "Param");
                    AnnotationMirror query = annotation(parameter, A + "Query");
                    AnnotationMirror body = annotation(parameter, A + "Body");
                    if (param != null) {
                        String name = nameOr(string(param, "value"), parameter);
                        if (!pathParams.contains(name)) {
                            fail(parameter, "@Param(\"" + name + "\") doesn't match the path " + path + ". Path parameters: "
                                + pathParams + ". Rename the parameter or the placeholder so they match.");
                        }
                        args.add(ctxVar + ".pathParam(" + q(name) + ", " + literal + ")");
                        paramJson.add("{\"name\":" + q(name) + ",\"in\":\"path\",\"type\":" + q(erasureOrPrimitive(type)) + "}");
                    } else if (query != null) {
                        String name = nameOr(string(query, "value"), parameter);
                        args.add(ctxVar + ".query(" + q(name) + ", " + literal + ")");
                        paramJson.add("{\"name\":" + q(name) + ",\"in\":\"query\",\"type\":" + q(erasureOrPrimitive(type)) + "}");
                    } else if (body != null) {
                        args.add(ctxVar + ".body(" + literal + ")");
                        bodyType = erasureOrPrimitive(type);
                        collectSchema(type);
                    } else if (type.getKind() == TypeKind.DECLARED && erasure(type).equals(CONTEXT)) {
                        args.add(ctxVar);
                    } else {
                        fail(parameter, "Parameter " + parameter.getSimpleName() + " of " + method.getSimpleName()
                            + " needs @Param, @Query or @Body, or must be a Context.");
                    }
                }

                List<String> guardExprs = new ArrayList<>(classGuards);
                guardExprs.addAll(guards(method, provided, external));
                AnnotationMirror status = annotation(method, A + "Status");
                int statusCode = status == null ? 0 : (Integer) value(status, "value").getValue();

                String call = node.var() + "." + method.getSimpleName() + "(" + String.join(", ", args) + ")";
                String source = controller.getQualifiedName() + "#" + method.getSimpleName();
                StringBuilder lambda = new StringBuilder();
                boolean returnsValue = method.getReturnType().getKind() != TypeKind.VOID;
                if (returnsValue) {
                    lambda.append("            var ").append(resultVar).append(" = ").append(call).append(";\n");
                    lambda.append("            ").append(ctxVar).append(statusCode > 0 ? ".status(" + statusCode + ")" : "")
                        .append(".json(").append(resultVar).append(");\n");
                    collectSchema(method.getReturnType());
                } else {
                    lambda.append("            ").append(call).append(";\n");
                    if (statusCode > 0) {
                        lambda.append("            ").append(ctxVar).append(".status(").append(statusCode).append(");\n");
                    }
                }
                code.add("        // " + httpMethod + " " + path + " -> " + controller.getSimpleName() + "." + method.getSimpleName() + "\n"
                    + "        " + appVar + ".route(HttpMethod." + httpMethod + ", " + q(path) + ", " + guardList(guardExprs) + ", " + ctxVar + " -> {\n"
                    + lambda
                    + "        }, " + q(source) + ");\n");

                routeJson.add("{\"method\":" + q(httpMethod) + ",\"path\":" + q(path)
                    + ",\"handler\":" + q(source)
                    + ",\"module\":" + q(module.getQualifiedName().toString())
                    + ",\"guards\":" + qList(guardTypes(controller, method))
                    + ",\"params\":[" + String.join(",", paramJson) + "]"
                    + ",\"body\":" + (bodyType == null ? "null" : q(bodyType))
                    + ",\"returns\":" + (returnsValue ? q(method.getReturnType().toString()) : "null")
                    + ",\"status\":" + (statusCode > 0 ? statusCode : returnsValue ? 200 : 204)
                    + "}");
            }
        }

        private List<String> guards(Element element, Map<String, Node> provided, Set<String> external) {
            List<String> expressions = new ArrayList<>();
            AnnotationMirror use = annotation(element, A + "UseGuards");
            if (use == null) {
                return expressions;
            }
            for (TypeElement guard : classes(use, "value")) {
                String type = guard.getQualifiedName().toString();
                TypeElement guardInterface = processingEnv.getElementUtils().getTypeElement(GUARD);
                if (guardInterface != null && !processingEnv.getTypeUtils().isAssignable(
                    processingEnv.getTypeUtils().erasure(guard.asType()), guardInterface.asType())) {
                    fail(element, guard.getSimpleName() + " is used in @UseGuards but doesn't implement Guard. Add `implements"
                        + " Guard` to it.");
                    continue;
                }
                if (provided.containsKey(type)) {
                    expressions.add(provided.get(type).var() + ".asMiddleware()");
                } else if (external.contains(type)) {
                    expressions.add(containerVar + ".get(" + type + ".class).asMiddleware()");
                } else {
                    fail(element, "Guard " + guard.getSimpleName() + " isn't available in " + module.getSimpleName()
                        + ". Add it to providers, or import a module that exports it.");
                }
            }
            return expressions;
        }

        private List<String> guardTypes(TypeElement controller, ExecutableElement method) {
            List<String> types = new ArrayList<>();
            for (Element e : List.of(controller, method)) {
                AnnotationMirror use = annotation(e, A + "UseGuards");
                if (use != null) {
                    classes(use, "value").forEach(t -> types.add(t.getQualifiedName().toString()));
                }
            }
            return types;
        }

        private void writeWiring(List<TypeElement> imports, List<Node> ordered, Map<String, Node> provided, List<String> routeCode) {
            StringBuilder s = new StringBuilder();
            if (!pkg.isEmpty()) {
                s.append("package ").append(pkg).append(";\n\n");
            }
            s.append("import dev.blackmarlin.core.MarlinApp;\n");
            if (!routeCode.isEmpty()) {
                s.append("import dev.blackmarlin.core.http.HttpMethod;\n");
            }
            s.append("import dev.blackmarlin.core.inject.Container;\n");
            s.append("import dev.blackmarlin.modules.ModuleWiring;\n");
            s.append("import java.util.List;\n");
            s.append("import javax.annotation.processing.Generated;\n\n");
            s.append("/**\n");
            s.append(" * Wiring for {@link ").append(module.getSimpleName()).append("}, generated by Black Marlin.\n");
            s.append(" * Don't edit this file: change the module and rebuild.\n");
            s.append(" */\n");
            s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
            s.append("public final class ").append(wiringName).append(" implements ModuleWiring {\n\n");
            s.append("    @Override\n    public Class<?> moduleType() {\n        return ")
                .append(module.getQualifiedName()).append(".class;\n    }\n\n");
            s.append("    @Override\n    public List<ModuleWiring> imports() {\n        return List.of(");
            List<String> importWirings = new ArrayList<>();
            for (TypeElement imported : imports) {
                String importedPkg = processingEnv.getElementUtils().getPackageOf(imported).getQualifiedName().toString();
                importWirings.add("new " + (importedPkg.isEmpty() ? "" : importedPkg + ".") + imported.getSimpleName() + "_Wiring()");
            }
            s.append(String.join(", ", importWirings)).append(");\n    }\n\n");
            s.append("    @Override\n    public void wire(Container ").append(containerVar).append(", MarlinApp ").append(appVar).append(") {\n");
            for (Node node : ordered) {
                s.append("        var ").append(node.var()).append(" = ").append(expand(node.factory(), provided)).append(";\n");
                s.append("        ").append(containerVar).append(".register(").append(node.type()).append(".class, ").append(node.var()).append(");\n");
            }
            if (!routeCode.isEmpty()) {
                s.append("\n");
                s.append(String.join("\n", routeCode));
            }
            s.append("    }\n}\n");

            try {
                var file = processingEnv.getFiler().createSourceFile((pkg.isEmpty() ? "" : pkg + ".") + wiringName, module);
                try (Writer writer = file.openWriter()) {
                    writer.write(s.toString());
                }
            } catch (IOException e) {
                error(module, "Cannot write " + wiringName + ": " + e.getMessage());
            }
        }

        private String expand(String factory, Map<String, Node> provided) {
            Matcher m = Pattern.compile("%([^%]+)%").matcher(factory);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String dep = m.group(1);
                Node local = provided.get(dep);
                m.appendReplacement(out, Matcher.quoteReplacement(local != null ? local.var() : containerVar + ".get(" + dep + ".class)"));
            }
            m.appendTail(out);
            return out.toString();
        }

        private void chooseLocalNames(List<List<TypeElement>> lists) {
            packageRoots.addAll(List.of("java", "javax", "dev"));
            addRoot(pkg);
            for (List<TypeElement> list : lists) {
                for (TypeElement type : list) {
                    addRoots(type.asType());
                    for (Element member : type.getEnclosedElements()) {
                        if (member instanceof ExecutableElement executable) {
                            addRoots(executable.getReturnType());
                            executable.getParameters().forEach(p -> addRoots(p.asType()));
                        }
                    }
                    addGuardRoots(type);
                    type.getEnclosedElements().forEach(this::addGuardRoots);
                }
            }
            for (Element member : module.getEnclosedElements()) {
                if (member instanceof ExecutableElement method) {
                    addRoots(method.getReturnType());
                    method.getParameters().forEach(p -> addRoots(p.asType()));
                }
            }
            containerVar = freeName("c", "container");
            appVar = freeName("app", "marlinApp");
            ctxVar = freeName("ctx", "context");
            resultVar = freeName("result", "response");
        }

        private void addGuardRoots(Element element) {
            AnnotationMirror use = annotation(element, A + "UseGuards");
            if (use != null) {
                classes(use, "value").forEach(g -> addRoots(g.asType()));
            }
        }

        private void addRoots(TypeMirror type) {
            if (type instanceof DeclaredType declared) {
                if (declared.asElement() instanceof TypeElement element) {
                    addRoot(processingEnv.getElementUtils().getPackageOf(element).getQualifiedName().toString());
                }
                declared.getTypeArguments().forEach(this::addRoots);
            } else if (type instanceof javax.lang.model.type.ArrayType array) {
                addRoots(array.getComponentType());
            }
        }

        private void addRoot(String packageName) {
            if (!packageName.isEmpty()) {
                int dot = packageName.indexOf('.');
                packageRoots.add(dot < 0 ? packageName : packageName.substring(0, dot));
            }
        }

        private String freeName(String preferred, String fallback) {
            if (!packageRoots.contains(preferred)) {
                return preferred;
            }
            String candidate = fallback;
            int i = 2;
            while (packageRoots.contains(candidate)) {
                candidate = fallback + i++;
            }
            return candidate;
        }

        private void fail(Element element, String message) {
            ok = false;
            error(element, message);
        }
    }

    // ------------------------------------------------------------------ schemas for OpenAPI

    private void collectSchema(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) {
            return;
        }
        DeclaredType declared = (DeclaredType) type;
        for (TypeMirror argument : declared.getTypeArguments()) {
            collectSchema(argument);
        }
        Element element = declared.asElement();
        if (element.getKind() != ElementKind.RECORD) {
            return;
        }
        String name = ((TypeElement) element).getQualifiedName().toString();
        if (schemaJson.containsKey(name)) {
            return;
        }
        schemaJson.put(name, "");
        List<String> fields = new ArrayList<>();
        for (RecordComponentElement component : ((TypeElement) element).getRecordComponents()) {
            fields.add("{\"name\":" + q(component.getSimpleName().toString()) + ",\"type\":" + q(component.asType().toString()) + "}");
            collectSchema(component.asType());
        }
        schemaJson.put(name, "[" + String.join(",", fields) + "]");
    }

    // ------------------------------------------------------------------ resources

    private void writeResources() {
        if (wirings.isEmpty()) {
            return;
        }
        try {
            FileObject services = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/services/dev.blackmarlin.modules.ModuleWiring");
            try (Writer w = services.openWriter()) {
                for (String wiring : wirings) {
                    w.write(wiring + "\n");
                }
            }
            StringBuilder schemas = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, String> e : schemaJson.entrySet()) {
                if (!first) {
                    schemas.append(',');
                }
                first = false;
                schemas.append(q(e.getKey())).append(':').append(e.getValue());
            }
            schemas.append('}');
            FileObject metadata = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/marlin/marlin-metadata.json");
            try (Writer w = metadata.openWriter()) {
                w.write("{\n  \"version\": 1,\n  \"generator\": " + q("marlin-processor " + VERSION) + ",\n"
                    + "  \"modules\": [\n    " + String.join(",\n    ", moduleJson) + "\n  ],\n"
                    + "  \"routes\": [\n    " + String.join(",\n    ", routeJson) + "\n  ],\n"
                    + "  \"schemas\": " + schemas + "\n}\n");
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "Cannot write Black Marlin metadata: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    private void error(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    private static String name(AnnotationMirror mirror) {
        return ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().toString();
    }

    private static String qualified(Element element) {
        return element instanceof TypeElement t ? t.getQualifiedName().toString() : element.toString();
    }

    private static AnnotationMirror annotation(Element element, String type) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (name(mirror).equals(type)) {
                return mirror;
            }
        }
        return null;
    }

    private AnnotationValue value(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
            : processingEnv.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private String string(AnnotationMirror mirror, String key) {
        AnnotationValue v = value(mirror, key);
        return v == null ? "" : (String) v.getValue();
    }

    private List<TypeElement> classes(AnnotationMirror mirror, String key) {
        List<TypeElement> out = new ArrayList<>();
        if (mirror == null) {
            return out;
        }
        AnnotationValue v = value(mirror, key);
        if (v == null) {
            return out;
        }
        Object raw = v.getValue();
        List<?> items = raw instanceof List<?> list ? list : List.of(v);
        for (Object item : items) {
            Object value = item instanceof AnnotationValue av ? av.getValue() : item;
            if (value instanceof DeclaredType declared) {
                out.add((TypeElement) declared.asElement());
            }
        }
        return out;
    }

    private String erasure(TypeMirror type) {
        TypeMirror erased = processingEnv.getTypeUtils().erasure(type);
        if (erased instanceof DeclaredType declared) {
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        }
        return erased.toString();
    }

    private String erasureOrPrimitive(TypeMirror type) {
        return type.getKind().isPrimitive() ? type.toString() : erasure(type);
    }

    private String classLiteral(TypeMirror type) {
        return erasureOrPrimitive(type) + ".class";
    }

    private static String nameOr(String explicit, VariableElement parameter) {
        return explicit.isEmpty() ? parameter.getSimpleName().toString() : explicit;
    }

    private static String joinPath(String base, String path) {
        StringBuilder out = new StringBuilder();
        for (String part : (base + "/" + path).split("/")) {
            if (!part.isEmpty()) {
                out.append('/').append(part);
            }
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    /** A local name for a provider; {@code used} already holds the wiring's own locals and package roots. */
    private static String uniqueVar(String name, Set<String> used, Set<String> packageRoots) {
        String base = Character.toLowerCase(name.charAt(0)) + name.substring(1);
        if (SourceVersion.isKeyword(base) || used.contains(base) || packageRoots.contains(base)) {
            base = base + "Provider";
        }
        String candidate = base;
        int i = 2;
        while (!used.add(candidate)) {
            candidate = base + i++;
        }
        return candidate;
    }

    private static String guardList(List<String> expressions) {
        return expressions.isEmpty() ? "List.of()" : "List.of(" + String.join(", ", expressions) + ")";
    }

    static String simple(String qualified) {
        int dot = qualified.lastIndexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    static String q(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                default -> out.append(c);
            }
        }
        return out.append('"').toString();
    }

    private static String qList(List<String> items) {
        List<String> quoted = new ArrayList<>();
        for (String item : items) {
            quoted.add(q(item));
        }
        return "[" + String.join(",", quoted) + "]";
    }
}
