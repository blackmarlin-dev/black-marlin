package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Generates the subclass that adds transactions and caching to a provider: each
 * {@code @Transactional} method runs through {@code Transactions.inTransaction}, each
 * {@code @Cached} method looks its key up first, and each {@code @CacheEvict} method evicts once
 * it returns. It's {@code <Class>_Transactional} for transactions only, else {@code <Class>_Cached}.
 * The wiring creates the subclass in place of the class, so no proxy or reflection is involved,
 * and a method that calls another one goes through the override.
 */
final class TransactionalSubclass {

    static final String ANNOTATION = "dev.blackmarlin.annotations.Transactional";
    static final String TRANSACTIONS = "dev.blackmarlin.core.tx.Transactions";
    static final String CACHED = "dev.blackmarlin.cache.Cached";
    static final String EVICT = "dev.blackmarlin.cache.CacheEvict";
    static final String EVICT_LIST = "dev.blackmarlin.cache.CacheEvict.List";
    static final String CACHES = "dev.blackmarlin.cache.Caches";

    /**
     * The subclass to create, and what its constructor needs besides the class's own parameters.
     * {@code store} is the provider the transactions run on: {@code Transactions}, or the class
     * named by {@code @Transactional(Mongo.class)}.
     */
    record Generated(String name, boolean transactions, boolean caches, String store) {
    }

    /** One method the subclass overrides, and what it adds. */
    private record Wrapped(ExecutableElement method, boolean transactional, AnnotationMirror cached,
                           List<AnnotationMirror> evicts) {
    }
    private static final List<String> ASYNC_TYPES = List.of("dev.blackmarlin.core.async.Promise",
        "java.util.concurrent.CompletionStage", "java.util.concurrent.Future");

    private final ProcessingEnvironment env;
    private final Set<String> written = new HashSet<>();

    TransactionalSubclass(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Whether the class or any method it declares is {@code @Transactional}, {@code @Cached} or {@code @CacheEvict}. */
    static boolean applies(TypeElement type) {
        if (has(type)) {
            return true;
        }
        return type.getEnclosedElements().stream().anyMatch(e -> e.getKind() == ElementKind.METHOD
            && (has(e) || caches(e)));
    }

    static boolean has(Element element) {
        return mirror(element, ANNOTATION) != null;
    }

    /** Whether the method is {@code @Cached} or {@code @CacheEvict}. */
    static boolean caches(Element element) {
        return mirror(element, CACHED) != null || !evicts(element).isEmpty();
    }

    static AnnotationMirror mirror(Element element, String annotation) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(annotation)) {
                return mirror;
            }
        }
        return null;
    }

    /** The method's {@code @CacheEvict} annotations, repeated or not. */
    static List<AnnotationMirror> evicts(Element element) {
        List<AnnotationMirror> out = new ArrayList<>();
        AnnotationMirror single = mirror(element, EVICT);
        if (single != null) {
            out.add(single);
        }
        AnnotationMirror list = mirror(element, EVICT_LIST);
        if (list != null) {
            Object value = CacheChecks.value(list, "value");
            if (value instanceof List<?> items) {
                for (Object item : items) {
                    if (item instanceof javax.lang.model.element.AnnotationValue av && av.getValue() instanceof AnnotationMirror m) {
                        out.add(m);
                    }
                }
            }
        }
        return out;
    }

    /** The subclass name: {@code Outer.Inner} becomes {@code Outer_Inner_Transactional} (or {@code _Cached}). */
    String name(TypeElement type, boolean caching) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String binary = type.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + (caching ? "_Cached" : "_Transactional");
    }

    /**
     * Checks the class and writes its subclass once.
     *
     * @return the subclass's qualified name, or empty after reporting an error through {@code fail}
     */
    Optional<Generated> ensure(TypeElement type, ExecutableElement constructor, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        boolean ok = true;
        String uses = type.getEnclosedElements().stream().anyMatch(TransactionalSubclass::caches) && !has(type)
            && type.getEnclosedElements().stream().noneMatch(TransactionalSubclass::has) ? "@Cached" : "@Transactional";
        if (type.getModifiers().contains(Modifier.FINAL)) {
            fail.accept(type, simple + " uses " + uses + ", so it can't be final: Black Marlin adds " + (uses.equals("@Cached") ? "caching" : "transactions") + " in a"
                + " generated subclass. Remove final from " + simple + ".");
            ok = false;
        }
        if (type.getModifiers().contains(Modifier.PRIVATE)) {
            fail.accept(type, simple + " uses " + uses + ", so it can't be private. Make it package-private or public.");
            ok = false;
        }
        if (type.getNestingKind() == NestingKind.MEMBER && !type.getModifiers().contains(Modifier.STATIC)) {
            fail.accept(type, simple + " uses " + uses + ", so it must be a top-level or static nested class."
                + " Add static to it.");
            ok = false;
        }
        if (!type.getTypeParameters().isEmpty()) {
            fail.accept(type, uses + " on the generic class " + simple + " isn't supported yet. Move the "
                + (uses.equals("@Cached") ? "cached" : "transactional") + " methods to a class without type parameters.");
            ok = false;
        }

        boolean classLevel = has(type);
        List<Wrapped> methods = new ArrayList<>();
        for (Element member : type.getEnclosedElements()) {
            if (member.getKind() != ElementKind.METHOD) {
                continue;
            }
            ExecutableElement method = (ExecutableElement) member;
            Set<Modifier> modifiers = method.getModifiers();
            boolean marked = has(method);
            boolean transactional = marked || (classLevel && modifiers.contains(Modifier.PUBLIC) && !modifiers.contains(Modifier.STATIC));
            AnnotationMirror cached = mirror(method, CACHED);
            List<AnnotationMirror> evicts = evicts(method);
            if (!transactional && cached == null && evicts.isEmpty()) {
                continue;
            }
            String name = method.getSimpleName().toString();
            String why = cached != null ? "@Cached method " + name : !evicts.isEmpty() ? "@CacheEvict method " + name
                : marked ? "@Transactional method " + name : name + " (public in @Transactional class " + simple + ")";
            String adds = cached != null || !evicts.isEmpty() ? "caching is" : "transactions are";
            if (modifiers.contains(Modifier.STATIC)) {
                fail.accept(method, why + " can't be static: " + adds + " added by overriding it. Make it an"
                    + " instance method.");
                ok = false;
                continue;
            }
            if (modifiers.contains(Modifier.PRIVATE)) {
                fail.accept(method, why + " can't be private: " + adds + " added by overriding it. Make it"
                    + " package-private or public.");
                ok = false;
                continue;
            }
            if (modifiers.contains(Modifier.FINAL)) {
                fail.accept(method, why + " can't be final: " + adds + " added by overriding it. Remove final.");
                ok = false;
                continue;
            }
            String async = asyncType(method.getReturnType());
            if (async != null) {
                String effect = cached != null ? "the cache would hold the " + MarlinProcessor.simple(async) + ", not its value"
                    : !evicts.isEmpty() ? "the eviction would run before the async work does"
                    : "the transaction would end before the async work runs";
                fail.accept(method, why + " returns " + MarlinProcessor.simple(async) + ", so " + effect + ". Return the"
                    + " value directly, and call " + name + " inside async(...) where you need it to run in the background.");
                ok = false;
                continue;
            }
            List<TypeMirror> checked = checkedExceptions(method);
            if (checked.size() > 1) {
                fail.accept(method, why + " declares several checked exceptions (" + String.join(", ",
                    checked.stream().map(t -> MarlinProcessor.simple(t.toString())).toList()) + "). "
                    + (adds.startsWith("caching") ? "Cached methods" : "Transactional methods")
                    + " can declare one: use a common supertype or wrap the others.");
                ok = false;
                continue;
            }
            if (!CacheChecks.method(env, method, cached, evicts, fail)) {
                ok = false;
                continue;
            }
            methods.add(new Wrapped(method, transactional, cached, evicts));
        }
        if (!ok || methods.isEmpty()) {
            return Optional.empty();
        }
        boolean caching = methods.stream().anyMatch(w -> w.cached() != null || !w.evicts().isEmpty());
        boolean transactions = methods.stream().anyMatch(Wrapped::transactional);
        String store = store(type, methods, fail);
        if (store == null) {
            return Optional.empty();
        }
        String subclass = name(type, caching);
        if (written.add(subclass) && env.getElementUtils().getTypeElement(subclass) == null) {
            write(type, subclass, constructor, methods, transactions, caching);
        }
        return Optional.of(new Generated(subclass, transactions, caching, store));
    }

    /**
     * The provider the class's transactions run on: the one {@code @Transactional(X.class)} names
     * on the class or its methods, or {@code Transactions} when none is named. Null after an error.
     */
    private String store(TypeElement type, List<Wrapped> methods, BiConsumer<Element, String> fail) {
        Map<String, Element> named = new LinkedHashMap<>();
        String onClass = named(mirror(type, ANNOTATION));
        if (onClass != null) {
            named.put(onClass, type);
        }
        for (Wrapped wrapped : methods) {
            String onMethod = wrapped.transactional() ? named(mirror(wrapped.method(), ANNOTATION)) : null;
            if (onMethod != null) {
                named.putIfAbsent(onMethod, wrapped.method());
            }
        }
        if (named.isEmpty()) {
            return TRANSACTIONS;
        }
        String simple = type.getSimpleName().toString();
        if (named.size() > 1) {
            fail.accept(type, simple + " names " + String.join(" and ", named.keySet().stream().map(MarlinProcessor::simple).toList())
                + " in @Transactional, but a class runs its transactions on one store, and no transaction spans two."
                + " Move the methods for each store into a class of their own.");
            return null;
        }
        Map.Entry<String, Element> only = named.entrySet().iterator().next();
        TypeElement chosen = env.getElementUtils().getTypeElement(only.getKey());
        TypeElement transactionsType = env.getElementUtils().getTypeElement(TRANSACTIONS);
        if (chosen == null || transactionsType == null || !env.getTypeUtils().isAssignable(
                env.getTypeUtils().erasure(chosen.asType()), env.getTypeUtils().erasure(transactionsType.asType()))) {
            fail.accept(only.getValue(), "@Transactional(" + MarlinProcessor.simple(only.getKey()) + ".class) names a class"
                + " that doesn't run transactions. Name a Transactions provider, such as Db or Mongo.");
            return null;
        }
        return only.getKey();
    }

    /** The class an {@code @Transactional} annotation names, or null for none ({@code void.class}). */
    private static String named(AnnotationMirror mirror) {
        if (mirror == null) {
            return null;
        }
        Object value = CacheChecks.value(mirror, "value");
        if (value instanceof javax.lang.model.type.DeclaredType declared) {
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        }
        return null;
    }

    private void write(TypeElement type, String subclass, ExecutableElement constructor, List<Wrapped> methods,
                       boolean withTransactions, boolean withCaches) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String simpleName = MarlinProcessor.simple(subclass);
        Set<String> paramNames = new HashSet<>();
        constructor.getParameters().forEach(p -> paramNames.add(p.getSimpleName().toString()));
        String txParam = free("transactions", paramNames);
        String cachesParam = free("caches", paramNames);

        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n");
        String what = withTransactions && withCaches ? "Adds transactions and caching to" : withCaches ? "Adds caching to"
            : "Runs the @Transactional methods of";
        s.append(" * ").append(what).append(" {@link ").append(type.getQualifiedName()).append("}")
            .append(withCaches ? "" : " in a transaction").append(", generated by Black Marlin.\n");
        s.append(" * The wiring creates this class in its place. Don't edit this file: change ")
            .append(type.getSimpleName()).append(" and rebuild.\n");
        s.append(" */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simpleName).append(" extends ").append(type.getQualifiedName()).append(" {\n\n");
        if (withTransactions) {
            s.append("    private final ").append(TRANSACTIONS).append(" transactions;\n");
        }
        Map<ExecutableElement, String> cacheFields = new LinkedHashMap<>();
        if (withCaches) {
            s.append("    private final ").append(CACHES).append(" caches;\n");
            Set<String> fields = new HashSet<>(Set.of("transactions", "caches"));
            for (Wrapped w : methods) {
                if (w.cached() != null) {
                    String field = free(w.method().getSimpleName() + "Cache", fields);
                    fields.add(field);
                    cacheFields.put(w.method(), field);
                    s.append("    private final dev.blackmarlin.cache.Cache<").append(cachedType(w.method())).append("> ")
                        .append(field).append(";\n");
                }
            }
        }
        s.append("\n");

        List<String> params = new ArrayList<>();
        List<String> args = new ArrayList<>();
        for (VariableElement p : constructor.getParameters()) {
            params.add(p.asType() + " " + p.getSimpleName());
            args.add(p.getSimpleName().toString());
        }
        if (withTransactions) {
            params.add(TRANSACTIONS + " " + txParam);
        }
        if (withCaches) {
            params.add(CACHES + " " + cachesParam);
        }
        s.append("    public ").append(simpleName).append("(").append(String.join(", ", params)).append(")")
            .append(throwsClause(constructor)).append(" {\n");
        s.append("        super(").append(String.join(", ", args)).append(");\n");
        if (withTransactions) {
            s.append("        this.transactions = ").append(txParam).append(";\n");
            s.append("        this.transactions.verifyAvailable();\n");
        }
        if (withCaches) {
            s.append("        this.caches = ").append(cachesParam).append(";\n");
            for (Wrapped w : methods) {
                if (w.cached() == null) {
                    continue;
                }
                Object ttl = CacheChecks.value(w.cached(), "ttl");
                Object local = CacheChecks.value(w.cached(), "local");
                s.append("        this.").append(cacheFields.get(w.method())).append(" = ").append(cachesParam).append(".cache(")
                    .append(RepositoryGenerator.q((String) CacheChecks.value(w.cached(), "value"))).append(", ")
                    .append(RepositoryGenerator.q(type.getQualifiedName() + "#" + w.method().getSimpleName())).append(", ")
                    .append(RepositoryGenerator.q(ttl == null ? "" : (String) ttl)).append(", ")
                    .append(Boolean.TRUE.equals(local)).append(", new tools.jackson.core.type.TypeReference<")
                    .append(cachedType(w.method())).append(">() {});\n");
            }
        }
        s.append("    }\n");

        for (Wrapped w : methods) {
            ExecutableElement method = w.method();
            s.append("\n    @Override\n    ");
            s.append(access(method));
            s.append(typeParameters(method));
            s.append(method.getReturnType()).append(' ').append(method.getSimpleName()).append('(');
            List<String> declared = new ArrayList<>();
            List<String> passed = new ArrayList<>();
            List<? extends VariableElement> parameters = method.getParameters();
            for (int i = 0; i < parameters.size(); i++) {
                VariableElement p = parameters.get(i);
                boolean varargs = method.isVarArgs() && i == parameters.size() - 1;
                String typeText = varargs && p.asType() instanceof ArrayType array
                    ? array.getComponentType() + "..." : p.asType().toString();
                declared.add(typeText + " " + p.getSimpleName());
                passed.add(p.getSimpleName().toString());
            }
            s.append(String.join(", ", declared)).append(")").append(throwsClause(method)).append(" {\n");
            String call = "super." + method.getSimpleName() + "(" + String.join(", ", passed) + ")";
            boolean isVoid = method.getReturnType().getKind() == TypeKind.VOID;
            if (w.cached() != null) {
                String inner = w.transactional() ? "this.transactions.inTransaction(() -> " + call + ")" : call;
                String get = optionalValue(method.getReturnType()) != null ? "getOptional" : "get";
                s.append("        return this.").append(cacheFields.get(method)).append('.').append(get).append("(new Object[] {")
                    .append(String.join(", ", CacheChecks.keyNames(method, w.cached()))).append("}, () -> ")
                    .append(inner).append(");\n");
            } else if (!w.evicts().isEmpty()) {
                Set<String> names = new HashSet<>(passed);
                String result = free("result", names);
                if (isVoid) {
                    if (w.transactional()) {
                        s.append("        this.transactions.inTransaction(() -> {\n");
                        s.append("            ").append(call).append(";\n");
                        s.append("            return null;\n");
                        s.append("        });\n");
                    } else {
                        s.append("        ").append(call).append(";\n");
                    }
                } else {
                    String inner = w.transactional() ? "this.transactions.inTransaction(() -> " + call + ")" : call;
                    s.append("        ").append(method.getReturnType()).append(' ').append(result).append(" = ").append(inner).append(";\n");
                }
                for (AnnotationMirror evict : w.evicts()) {
                    String cache = RepositoryGenerator.q((String) CacheChecks.value(evict, "value"));
                    if (Boolean.TRUE.equals(CacheChecks.value(evict, "all"))) {
                        s.append("        this.caches.clear(").append(cache).append(");\n");
                    } else {
                        s.append("        this.caches.evict(").append(cache).append(", new Object[] {")
                            .append(String.join(", ", CacheChecks.keyNames(method, evict))).append("});\n");
                    }
                }
                if (!isVoid) {
                    s.append("        return ").append(result).append(";\n");
                }
            } else if (isVoid) {
                s.append("        this.transactions.inTransaction(() -> {\n");
                s.append("            ").append(call).append(";\n");
                s.append("            return null;\n");
                s.append("        });\n");
            } else {
                s.append("        return this.transactions.inTransaction(() -> ").append(call).append(");\n");
            }
            s.append("    }\n");
        }
        s.append("}\n");

        try {
            var file = env.getFiler().createSourceFile(subclass, type);
            try (Writer writer = file.openWriter()) {
                writer.write(s.toString());
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR,
                "Cannot write " + subclass + ": " + e.getMessage(), type);
        }
    }

    private static String free(String base, Set<String> taken) {
        String name = base;
        for (int i = 2; taken.contains(name); i++) {
            name = base + i;
        }
        return name;
    }

    /** What the cache holds: the value inside an Optional, and boxes for primitives. */
    private String cachedType(ExecutableElement method) {
        TypeMirror returned = method.getReturnType();
        TypeMirror inside = optionalValue(returned);
        if (inside != null) {
            return inside.toString();
        }
        if (returned.getKind().isPrimitive()) {
            return env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) returned).getQualifiedName().toString();
        }
        return returned.toString();
    }

    /** The type inside {@code Optional<T>}, or null for other types. */
    static TypeMirror optionalValue(TypeMirror type) {
        if (type instanceof javax.lang.model.type.DeclaredType declared
            && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals("java.util.Optional")
            && declared.getTypeArguments().size() == 1) {
            return declared.getTypeArguments().getFirst();
        }
        return null;
    }

    private static String access(ExecutableElement method) {
        if (method.getModifiers().contains(Modifier.PUBLIC)) {
            return "public ";
        }
        return method.getModifiers().contains(Modifier.PROTECTED) ? "protected " : "";
    }

    private static String typeParameters(ExecutableElement method) {
        if (method.getTypeParameters().isEmpty()) {
            return "";
        }
        List<String> out = new ArrayList<>();
        for (TypeParameterElement parameter : method.getTypeParameters()) {
            List<String> bounds = parameter.getBounds().stream().map(TypeMirror::toString)
                .filter(b -> !b.equals("java.lang.Object")).toList();
            out.add(parameter.getSimpleName() + (bounds.isEmpty() ? "" : " extends " + String.join(" & ", bounds)));
        }
        return "<" + String.join(", ", out) + "> ";
    }

    private static String throwsClause(ExecutableElement executable) {
        if (executable.getThrownTypes().isEmpty()) {
            return "";
        }
        return " throws " + String.join(", ", executable.getThrownTypes().stream().map(TypeMirror::toString).toList());
    }

    private List<TypeMirror> checkedExceptions(ExecutableElement method) {
        var types = env.getTypeUtils();
        TypeMirror runtime = env.getElementUtils().getTypeElement("java.lang.RuntimeException").asType();
        TypeMirror error = env.getElementUtils().getTypeElement("java.lang.Error").asType();
        return method.getThrownTypes().stream()
            .filter(t -> !types.isAssignable(t, runtime) && !types.isAssignable(t, error))
            .map(t -> (TypeMirror) t)
            .toList();
    }

    private String asyncType(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) {
            return null;
        }
        var types = env.getTypeUtils();
        for (String name : ASYNC_TYPES) {
            TypeElement async = env.getElementUtils().getTypeElement(name);
            if (async != null && types.isAssignable(types.erasure(type), types.erasure(async.asType()))) {
                return name;
            }
        }
        return null;
    }
}
