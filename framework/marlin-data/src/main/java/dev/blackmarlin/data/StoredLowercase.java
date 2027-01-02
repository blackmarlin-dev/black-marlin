package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enums stored as their constants' names in lowercase. It's for enums whose source can't carry
 * {@link Stored}: ones in a project or library that doesn't depend on Black Marlin, such as a
 * domain module kept free of frameworks. Put it on any class of the app, such as the module that
 * provides the repositories:
 *
 * <pre>{@code
 * @StoredLowercase({ExecutionState.class, ExecutionEvent.class})
 * @Module(providers = Executions.class)
 * public class ExecutionModule {}
 * }</pre>
 *
 * {@code WAITING_HUMAN} is then stored as {@code waiting_human} in every table, query parameter
 * and {@code select()} condition, and the build writes {@code ExecutionState_Stored} and checks
 * the values as it does for {@code @Stored}. An enum keeps one stored form: one named here can't
 * also have {@code @Stored} constants.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface StoredLowercase {

    /** The enums stored by their lowercase names. */
    Class<? extends Enum<?>>[] value();
}
