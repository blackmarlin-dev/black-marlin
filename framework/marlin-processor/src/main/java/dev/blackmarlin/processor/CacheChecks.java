package dev.blackmarlin.processor;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Build-time checks of {@code @Cached} and {@code @CacheEvict}: each method on its own (names,
 * ttl, keys that make stable values), and, once every round is seen, that each cache name has one
 * {@code @Cached} method and each eviction's key matches it.
 */
final class CacheChecks {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");
    private static final Set<String> VALUE_TYPES = Set.of("java.lang.String", "java.lang.Boolean", "java.lang.Character",
        "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
        "java.util.UUID", "java.math.BigDecimal", "java.math.BigInteger");

    /** A cache as its {@code @Cached} method declares it. */
    private record Declared(ExecutableElement method, List<TypeMirror> key) {
    }

    /** A {@code @CacheEvict} to match against its cache. */
    private record Eviction(ExecutableElement method, String cache, List<TypeMirror> key, boolean all) {
    }

    private final ProcessingEnvironment env;
    private final Map<String, Declared> declared = new LinkedHashMap<>();
    private final List<Eviction> evictions = new ArrayList<>();
    private final Set<Element> seen = new java.util.HashSet<>();

    CacheChecks(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Remembers the round's caches and evictions; duplicate names are reported as they're found. */
    void collect(RoundEnvironment round, BiConsumer<Element, String> fail) {
        TypeElement cachedType = env.getElementUtils().getTypeElement(TransactionalSubclass.CACHED);
        if (cachedType == null) {
            return;
        }
        for (Element element : round.getElementsAnnotatedWith(cachedType)) {
            if (!(element instanceof ExecutableElement method)) {
                continue;
            }
            AnnotationMirror cached = TransactionalSubclass.mirror(method, TransactionalSubclass.CACHED);
            String name = (String) value(cached, "value");
            Declared earlier = declared.get(name);
            if (earlier != null && !earlier.method().equals(method)) {
                fail.accept(method, "Cache " + name + " is filled by two @Cached methods: " + where(earlier.method())
                    + " and " + where(method) + ". Give one another name, such as @Cached(\"" + name + "-summary\").");
            } else {
                declared.put(name, new Declared(method, keyTypes(method, cached)));
            }
        }
        for (String annotation : List.of(TransactionalSubclass.EVICT, TransactionalSubclass.EVICT_LIST)) {
            TypeElement type = env.getElementUtils().getTypeElement(annotation);
            if (type == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(type)) {
                if (element instanceof ExecutableElement method && seen.add(method)) {
                    for (AnnotationMirror evict : TransactionalSubclass.evicts(method)) {
                        evictions.add(new Eviction(method, (String) value(evict, "value"), keyTypes(method, evict),
                            Boolean.TRUE.equals(value(evict, "all"))));
                    }
                }
            }
        }
    }

    /** Checks each eviction against its cache, once every round is in. */
    void finish(BiConsumer<Element, String> reported) {
        var types = env.getTypeUtils();
        // Elements kept from earlier rounds have lost their source positions by now: report on this
        // round's copy of the method, so the error names its file and line.
        BiConsumer<Element, String> fail = (element, message) -> reported.accept(RoundElements.current(env, element), message);
        for (Eviction e : evictions) {
            Declared cache = declared.get(e.cache());
            if (cache == null) {
                fail.accept(e.method(), "@CacheEvict on " + where(e.method()) + " names cache " + e.cache() + ", but no @Cached"
                    + " method fills it. " + (declared.isEmpty() ? "Add @Cached(\"" + e.cache() + "\") to the method that loads it."
                    : "Caches here: " + String.join(", ", new TreeSet<>(declared.keySet())) + "."));
                continue;
            }
            if (e.all()) {
                continue;
            }
            boolean matches = e.key().size() == cache.key().size();
            for (int i = 0; matches && i < e.key().size(); i++) {
                TypeMirror given = box(e.key().get(i));
                TypeMirror wanted = box(cache.key().get(i));
                matches = types.isAssignable(types.erasure(given), types.erasure(wanted));
            }
            if (!matches) {
                fail.accept(e.method(), "@CacheEvict on " + where(e.method()) + " evicts " + e.cache() + " by (" + names(e.key())
                    + "), but its key is (" + names(cache.key()) + "), from " + where(cache.method()) + ". Name parameters that"
                    + " match, in order, with key = {...}, or use all = true to clear the cache.");
            }
        }
    }

    /** Checks one method's annotations; false after reporting a problem. */
    static boolean method(ProcessingEnvironment env, ExecutableElement method, AnnotationMirror cached,
                          List<AnnotationMirror> evicts, BiConsumer<Element, String> fail) {
        String name = method.getSimpleName().toString();
        boolean ok = true;
        if (cached != null) {
            if (!evicts.isEmpty()) {
                fail.accept(method, name + " is both @Cached and @CacheEvict. A method either reads through a cache or"
                    + " changes the data; move the eviction to the method that changes it.");
                return false;
            }
            if (method.getReturnType().getKind() == TypeKind.VOID) {
                fail.accept(method, "@Cached method " + name + " returns nothing, so there's nothing to cache. Return the value,"
                    + " or remove @Cached.");
                return false;
            }
            if (!method.getTypeParameters().isEmpty()) {
                fail.accept(method, "@Cached method " + name + " has type parameters, so its cache can't know what it holds."
                    + " Give it a concrete return type.");
                return false;
            }
            ok &= name(method, cached, "@Cached", fail);
            Object ttl = value(cached, "ttl");
            if (ttl instanceof String text && !text.isBlank()) {
                try {
                    Duration d = Duration.parse(text);
                    if (d.isNegative() || d.isZero()) {
                        throw new DateTimeParseException("not positive", text, 0);
                    }
                } catch (DateTimeParseException e) {
                    fail.accept(method, "@Cached(ttl = \"" + text + "\") on " + name + " isn't a positive ISO-8601 duration. Use"
                        + " one such as \"PT10M\" (10 minutes) or \"PT30S\".");
                    ok = false;
                }
            }
            ok &= keys(env, method, cached, "@Cached", fail);
            if (!Boolean.TRUE.equals(value(cached, "local"))) {
                String encrypted = encrypted(method.getReturnType(), 0);
                if (encrypted != null) {
                    fail.accept(method, "@Cached method " + name + " returns " + encrypted + ", which is @Encrypt, so the cache"
                        + " would hold it decrypted, in Redis when marlin.cache.store is redis. Add local = true to keep this"
                        + " cache in the app's memory, or return a type without it.");
                    ok = false;
                }
            }
        }
        for (AnnotationMirror evict : evicts) {
            ok &= name(method, evict, "@CacheEvict", fail);
            boolean all = Boolean.TRUE.equals(value(evict, "all"));
            List<String> key = strings(value(evict, "key"));
            if (all && !key.isEmpty()) {
                fail.accept(method, "@CacheEvict(all = true) on " + name + " clears the whole cache, so key = {...} means"
                    + " nothing. Remove one of them.");
                ok = false;
            } else if (!all) {
                ok &= keys(env, method, evict, "@CacheEvict", fail);
            }
        }
        return ok;
    }

    private static boolean name(ExecutableElement method, AnnotationMirror annotation, String kind, BiConsumer<Element, String> fail) {
        String name = (String) value(annotation, "value");
        if (name == null || !NAME.matcher(name).matches()) {
            fail.accept(method, kind + "(\"" + name + "\") on " + method.getSimpleName() + " isn't a usable cache name. Use"
                + " letters, digits, '-', '_' and '.', such as \"products\": it's part of config keys and Redis keys.");
            return false;
        }
        return true;
    }

    private static boolean keys(ProcessingEnvironment env, ExecutableElement method, AnnotationMirror annotation, String kind,
                                BiConsumer<Element, String> fail) {
        List<String> names = strings(value(annotation, "key"));
        List<String> params = method.getParameters().stream().map(p -> p.getSimpleName().toString()).toList();
        for (String n : names) {
            if (!params.contains(n)) {
                fail.accept(method, kind + "(key = \"" + n + "\") on " + method.getSimpleName() + " names no parameter. "
                    + (params.isEmpty() ? method.getSimpleName() + " has none." : "Its parameters: " + String.join(", ", params) + "."));
                return false;
            }
        }
        for (String n : keyNames(method, annotation)) {
            VariableElement p = method.getParameters().get(params.indexOf(n));
            String problem = keyProblem(env, p.asType(), 0);
            if (problem != null) {
                fail.accept(p, kind + " on " + method.getSimpleName() + " keys by " + n + ", " + problem + " Name the parameters"
                    + " that identify the result with key = {...}: ids, strings, enums, java.time values or records.");
                return false;
            }
        }
        return true;
    }

    /** Why a type can't be part of a key, or null when it makes a stable value. */
    private static String keyProblem(ProcessingEnvironment env, TypeMirror type, int depth) {
        if (type.getKind().isPrimitive()) {
            return null;
        }
        if (type instanceof ArrayType array) {
            return keyProblem(env, array.getComponentType(), depth + 1);
        }
        if (!(type instanceof DeclaredType declared) || depth > 4) {
            return "whose type " + type + " has no stable value form.";
        }
        TypeElement element = (TypeElement) declared.asElement();
        String qualified = element.getQualifiedName().toString();
        if (VALUE_TYPES.contains(qualified) || qualified.startsWith("java.time.") || element.getKind() == ElementKind.ENUM) {
            return null;
        }
        if (qualified.equals("java.util.List")) {
            return declared.getTypeArguments().isEmpty() ? "a raw List." : keyProblem(env, declared.getTypeArguments().getFirst(), depth + 1);
        }
        if (qualified.equals("java.util.Set") || qualified.equals("java.util.Map") || qualified.equals("java.util.Collection")) {
            return "a " + MarlinProcessor.simple(qualified) + ", whose order isn't stable, so equal values could make different"
                + " keys. Pass a sorted List instead.";
        }
        if (element.getKind() == ElementKind.RECORD) {
            for (RecordComponentElement component : element.getRecordComponents()) {
                String problem = keyProblem(env, component.asType(), depth + 1);
                if (problem != null) {
                    return "a " + element.getSimpleName() + " whose " + component.getSimpleName() + " is " + problem;
                }
            }
            return null;
        }
        return "a " + element.getSimpleName() + ", which has no stable value form for a key.";
    }

    /** The first {@code @Encrypt} component reachable from the type, as {@code Record.component}, or null. */
    private static String encrypted(TypeMirror type, int depth) {
        if (!(type instanceof DeclaredType declared) || depth > 3) {
            return null;
        }
        for (TypeMirror argument : declared.getTypeArguments()) {
            String found = encrypted(argument, depth + 1);
            if (found != null) {
                return found;
            }
        }
        TypeElement element = (TypeElement) declared.asElement();
        if (element.getKind() != ElementKind.RECORD) {
            return null;
        }
        for (RecordComponentElement component : element.getRecordComponents()) {
            boolean marked = TransactionalSubclass.mirror(component, "dev.blackmarlin.data.Encrypt") != null
                || component.getAccessor() != null && TransactionalSubclass.mirror(component.getAccessor(), "dev.blackmarlin.data.Encrypt") != null
                || element.getEnclosedElements().stream().anyMatch(e -> e.getKind() == ElementKind.FIELD
                    && e.getSimpleName().equals(component.getSimpleName())
                    && TransactionalSubclass.mirror(e, "dev.blackmarlin.data.Encrypt") != null);
            if (marked) {
                return element.getSimpleName() + "." + component.getSimpleName();
            }
            String found = encrypted(component.asType(), depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** The key's parameter names: those {@code key} lists, or all of them. */
    static List<String> keyNames(ExecutableElement method, AnnotationMirror annotation) {
        List<String> names = strings(value(annotation, "key"));
        return names.isEmpty() ? method.getParameters().stream().map(p -> p.getSimpleName().toString()).toList() : names;
    }

    private List<TypeMirror> keyTypes(ExecutableElement method, AnnotationMirror annotation) {
        List<TypeMirror> out = new ArrayList<>();
        for (String n : keyNames(method, annotation)) {
            method.getParameters().stream().filter(p -> p.getSimpleName().contentEquals(n)).findFirst().ifPresent(p -> out.add(p.asType()));
        }
        return out;
    }

    private TypeMirror box(TypeMirror type) {
        return type.getKind().isPrimitive() ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).asType() : type;
    }

    /** An annotation's explicitly set value: a String, Boolean, or a List of AnnotationValue; null when left at its default. */
    static Object value(AnnotationMirror mirror, String name) {
        for (var entry : mirror.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(name)) {
                return entry.getValue().getValue();
            }
        }
        return null;
    }

    private static List<String> strings(Object value) {
        if (value instanceof String single) {
            return List.of(single);
        }
        if (value instanceof List<?> items) {
            return items.stream().map(i -> i instanceof AnnotationValue av ? String.valueOf(av.getValue()) : String.valueOf(i)).toList();
        }
        return List.of();
    }

    private static String where(ExecutableElement method) {
        return method.getEnclosingElement().getSimpleName() + "." + method.getSimpleName();
    }

    private static String names(List<TypeMirror> types) {
        return String.join(", ", types.stream().map(t -> MarlinProcessor.simple(t.toString())).toList());
    }
}
