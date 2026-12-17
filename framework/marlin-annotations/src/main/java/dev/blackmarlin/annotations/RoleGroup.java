package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signed-in callers in one of these role groups may call this route; others get 401 or 403. A
 * caller is in a role group when they holds one of its roles.
 *
 * <p>Define a group once, as a {@code static final String} constant whose value is the group's
 * name, with {@link Members} for members listed in code or {@link Stored} for members kept in the
 * database ({@code marlin add access}):
 *
 * <pre>{@code
 * public final class Groups {
 *     @RoleGroup.Members({"BACKEND", "FRONTEND"})
 *     public static final String ENGINEERING = "ENGINEERING";
 *
 *     @RoleGroup.Stored
 *     public static final String ON_CALL = "ON_CALL";
 * }
 *
 * @RoleGroup(Groups.ENGINEERING)
 * @RoleGroup(value = {Groups.ENGINEERING, Groups.ON_CALL}, match = ALL)
 * }</pre>
 *
 * <p>An unknown group name, or a permission group named here, fails the build. With other
 * access annotations on the same route, the caller needs all of them. On a method it replaces
 * the controller's rule.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RoleGroup {

    /** The group names, such as {@code "ENGINEERING"}. */
    String[] value();

    /** {@link Match#ANY} (the default) needs one of the groups; {@link Match#ALL} needs a role from each group. */
    Match match() default Match.ANY;

    /** Defines a role group whose members are listed in code. Goes on a {@code static final String} constant. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.FIELD)
    @interface Members {

        /** The roles in the group. A caller with any of them is in the group. */
        String[] value();
    }

    /**
     * Defines a role group whose members are kept by the app's {@code AccessSource}, such as
     * the database with {@code marlin add access}. Goes on a {@code static final String} constant.
     */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.FIELD)
    @interface Stored {
    }
}
