package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a method in one database transaction: it commits when the method returns and rolls back
 * when it throws. On a class it applies to every public method the class declares.
 *
 * <p>The processor generates a subclass, {@code <Class>_Transactional}, that overrides each
 * method, and the wiring creates that subclass instead. So the class and its transactional
 * methods must not be final or private, and the class must be listed in a module's providers,
 * not created by a {@code @Provides} method. A transactional method calling another one joins
 * the same transaction. The module needs a {@code Transactions} provider, such as a {@code Db}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Transactional {}
