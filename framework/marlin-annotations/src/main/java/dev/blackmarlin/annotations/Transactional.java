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
 *
 * <p>When the module can see more than one, such as a {@code Db} and a {@code Mongo}, name the
 * one the class uses: {@code @Transactional(Mongo.class)}. A class runs all its transactions on
 * one store; a transaction never spans two.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Transactional {

    /**
     * The {@code Transactions} provider to run on, such as {@code Db.class} or {@code Mongo.class}.
     * Needed only when the module can see more than one.
     *
     * @return the provider's class, or {@code void.class} for the module's only one
     */
    Class<?> value() default void.class;
}
