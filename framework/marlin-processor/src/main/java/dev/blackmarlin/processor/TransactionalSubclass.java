package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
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
 * Generates {@code <Class>_Transactional}, a subclass that runs each {@code @Transactional}
 * method through {@code Transactions.inTransaction}. The wiring creates the subclass in place of
 * the class, so no proxy or reflection is involved, and a transactional method that calls another
 * one goes through the override and joins the same transaction.
 */
final class TransactionalSubclass {

    static final String ANNOTATION = "dev.blackmarlin.annotations.Transactional";
    static final String TRANSACTIONS = "dev.blackmarlin.core.tx.Transactions";
    private static final List<String> ASYNC_TYPES = List.of("dev.blackmarlin.core.async.Promise",
        "java.util.concurrent.CompletionStage", "java.util.concurrent.Future");

    private final ProcessingEnvironment env;
    private final Set<String> written = new HashSet<>();

    TransactionalSubclass(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Whether the class or any method it declares is {@code @Transactional}. */
    static boolean applies(TypeElement type) {
        if (has(type)) {
            return true;
        }
        return type.getEnclosedElements().stream().anyMatch(e -> e.getKind() == ElementKind.METHOD && has(e));
    }

    static boolean has(Element element) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(ANNOTATION)) {
                return true;
            }
        }
        return false;
    }

    /** The subclass name: {@code Outer.Inner} becomes {@code Outer_Inner_Transactional}. */
    String name(TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String binary = type.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_Transactional";
    }

    /**
     * Checks the class and writes its subclass once.
     *
     * @return the subclass's qualified name, or empty after reporting an error through {@code fail}
     */
    Optional<String> ensure(TypeElement type, ExecutableElement constructor, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        boolean ok = true;
        if (type.getModifiers().contains(Modifier.FINAL)) {
            fail.accept(type, simple + " uses @Transactional, so it can't be final: Black Marlin adds transactions in a"
                + " generated subclass. Remove final from " + simple + ".");
            ok = false;
        }
        if (type.getModifiers().contains(Modifier.PRIVATE)) {
            fail.accept(type, simple + " uses @Transactional, so it can't be private. Make it package-private or public.");
            ok = false;
        }
        if (type.getNestingKind() == NestingKind.MEMBER && !type.getModifiers().contains(Modifier.STATIC)) {
            fail.accept(type, simple + " uses @Transactional, so it must be a top-level or static nested class."
                + " Add static to it.");
            ok = false;
        }
        if (!type.getTypeParameters().isEmpty()) {
            fail.accept(type, "@Transactional on the generic class " + simple + " isn't supported yet. Move the"
                + " transactional methods to a class without type parameters.");
            ok = false;
        }

        boolean classLevel = has(type);
        List<ExecutableElement> methods = new ArrayList<>();
        for (Element member : type.getEnclosedElements()) {
            if (member.getKind() != ElementKind.METHOD) {
                continue;
            }
            ExecutableElement method = (ExecutableElement) member;
            Set<Modifier> modifiers = method.getModifiers();
            boolean marked = has(method);
            if (!marked && !(classLevel && modifiers.contains(Modifier.PUBLIC) && !modifiers.contains(Modifier.STATIC))) {
                continue;
            }
            String name = method.getSimpleName().toString();
            String why = marked ? "@Transactional method " + name : name + " (public in @Transactional class " + simple + ")";
            if (modifiers.contains(Modifier.STATIC)) {
                fail.accept(method, why + " can't be static: transactions are added by overriding it. Make it an"
                    + " instance method.");
                ok = false;
                continue;
            }
            if (modifiers.contains(Modifier.PRIVATE)) {
                fail.accept(method, why + " can't be private: transactions are added by overriding it. Make it"
                    + " package-private or public.");
                ok = false;
                continue;
            }
            if (modifiers.contains(Modifier.FINAL)) {
                fail.accept(method, why + " can't be final: transactions are added by overriding it. Remove final.");
                ok = false;
                continue;
            }
            String async = asyncType(method.getReturnType());
            if (async != null) {
                fail.accept(method, why + " returns " + MarlinProcessor.simple(async) + ", so the transaction would end"
                    + " before the async work runs. Return the value directly, and call " + name
                    + " inside async(...) where you need it to run in the background.");
                ok = false;
                continue;
            }
            List<TypeMirror> checked = checkedExceptions(method);
            if (checked.size() > 1) {
                fail.accept(method, why + " declares several checked exceptions (" + String.join(", ",
                    checked.stream().map(t -> MarlinProcessor.simple(t.toString())).toList()) + "). Transactional methods"
                    + " can declare one: use a common supertype or wrap the others.");
                ok = false;
                continue;
            }
            methods.add(method);
        }
        if (!ok || methods.isEmpty()) {
            return Optional.empty();
        }
        String subclass = name(type);
        if (written.add(subclass) && env.getElementUtils().getTypeElement(subclass) == null) {
            write(type, subclass, constructor, methods);
        }
        return Optional.of(subclass);
    }

    private void write(TypeElement type, String subclass, ExecutableElement constructor, List<ExecutableElement> methods) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String simpleName = MarlinProcessor.simple(subclass);
        Set<String> paramNames = new HashSet<>();
        constructor.getParameters().forEach(p -> paramNames.add(p.getSimpleName().toString()));
        String txParam = "transactions";
        for (int i = 2; paramNames.contains(txParam); i++) {
            txParam = "transactions" + i;
        }

        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n");
        s.append(" * Runs the @Transactional methods of {@link ").append(type.getQualifiedName())
            .append("} in a transaction, generated by Black Marlin.\n");
        s.append(" * The wiring creates this class in its place. Don't edit this file: change ")
            .append(type.getSimpleName()).append(" and rebuild.\n");
        s.append(" */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simpleName).append(" extends ").append(type.getQualifiedName()).append(" {\n\n");
        s.append("    private final ").append(TRANSACTIONS).append(" transactions;\n\n");

        List<String> params = new ArrayList<>();
        List<String> args = new ArrayList<>();
        for (VariableElement p : constructor.getParameters()) {
            params.add(p.asType() + " " + p.getSimpleName());
            args.add(p.getSimpleName().toString());
        }
        params.add(TRANSACTIONS + " " + txParam);
        s.append("    public ").append(simpleName).append("(").append(String.join(", ", params)).append(")")
            .append(throwsClause(constructor)).append(" {\n");
        s.append("        super(").append(String.join(", ", args)).append(");\n");
        s.append("        this.transactions = ").append(txParam).append(";\n");
        s.append("    }\n");

        for (ExecutableElement method : methods) {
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
            if (method.getReturnType().getKind() == TypeKind.VOID) {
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
