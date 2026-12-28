package dev.blackmarlin.processor;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;

/**
 * marlin-money's types as columns (ADR 0083, phase 3), known by name so the processor doesn't
 * need marlin-money: an {@code @InCurrency("NGN") Money} is one {@code numeric} column, and a
 * {@code Currency} a text column holding the code.
 */
final class MoneyTypes {

    static final String MONEY = "dev.blackmarlin.money.Money";
    static final String CURRENCY = "dev.blackmarlin.money.Currency";
    static final String IN_CURRENCY = "dev.blackmarlin.money.InCurrency";
    static final String COLUMNS = "dev.blackmarlin.money.MoneyColumns";

    private MoneyTypes() {
    }

    static boolean isMoney(TypeMirror type) {
        return named(type, MONEY);
    }

    static boolean isCurrency(TypeMirror type) {
        return named(type, CURRENCY);
    }

    private static boolean named(TypeMirror type, String name) {
        return type instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName().contentEquals(name);
    }

    /** The code {@code @InCurrency} on {@code element} names, or null without one. */
    static String inCurrency(Element element) {
        if (element == null) {
            return null;
        }
        for (AnnotationMirror m : element.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(IN_CURRENCY)) {
                for (var e : m.getElementValues().entrySet()) {
                    ExecutableElement key = e.getKey();
                    AnnotationValue value = e.getValue();
                    if (key.getSimpleName().contentEquals("value")) {
                        return String.valueOf(value.getValue());
                    }
                }
            }
        }
        return null;
    }

    /** Whether {@code code} is written like a currency code. */
    static boolean validCode(String code) {
        return code != null && code.matches("[A-Z][A-Z0-9]{1,11}");
    }

    /** The decimals an ISO 4217 currency has, from the JDK's table, or -1 for a declared currency. */
    static int isoScale(String code) {
        try {
            return java.util.Currency.getInstance(code).getDefaultFractionDigits();
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    /** Words that name an amount of money in a component's name, at its end: unitPrice, totalAmount, subtotal. */
    private static final java.util.List<String> MONEY_WORDS = java.util.List.of("amount", "price", "balance", "fee", "total",
        "cost", "salary");

    /**
     * Warns about each {@code double} or {@code float} component of {@code record} whose name says it holds money (ADR
     * 0083, section 8). {@code @SuppressWarnings("marlin:money")} on the component or the record hides it.
     */
    static void warnFloats(javax.annotation.processing.ProcessingEnvironment env, TypeElement record) {
        if (suppressed(record)) {
            return;
        }
        for (var component : record.getRecordComponents()) {
            String type = component.asType().toString();
            String name = component.getSimpleName().toString();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (!java.util.List.of("double", "float", "java.lang.Double", "java.lang.Float").contains(type)
                || MONEY_WORDS.stream().noneMatch(lower::endsWith) || suppressed(component)) {
                continue;
            }
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.WARNING, record.getSimpleName() + "." + name + " is a "
                + type.replace("java.lang.", "") + ", which can't hold amounts such as 0.10 exactly, so sums drift. Use Money"
                + " (marlin add money) or BigDecimal. If it isn't money, @SuppressWarnings(\"marlin:money\") hides this.",
                component);
        }
    }

    private static boolean suppressed(Element element) {
        SuppressWarnings s = element.getAnnotation(SuppressWarnings.class);
        return s != null && java.util.Arrays.asList(s.value()).contains("marlin:money");
    }

    /** The message for Money without {@code @InCurrency} where a column must hold it. */
    static String needsCurrency(String where, String name) {
        String snake = RepositoryGenerator.snake(name);
        return where + " is Money, which needs a currency to be stored in one column. Add @InCurrency(\"NGN\") (with"
            + " your currency) for a numeric column of " + name + ". For amounts in several currencies, use two"
            + " components, BigDecimal " + name + "Amount and Currency " + name + "Currency, in columns " + snake
            + "_amount and " + snake + "_currency.";
    }
}
