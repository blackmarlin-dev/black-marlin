package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a NestJS-style module: what it imports, owns and shares. The annotation processor checks the module graph and generates {@code <Module>_Wiring} as readable Java source.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Module {

    /** Modules whose exported providers this module may use. */
    Class<?>[] imports() default {};

    /** Controllers this module serves. */
    Class<?>[] controllers() default {};

    /** Providers this module creates. They are private unless exported. */
    Class<?>[] providers() default {};

    /** Providers other modules may use when they import this module. */
    Class<?>[] exports() default {};
}
