package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signed-in callers in one of these permission groups may call this route; others get 401 or 403. A
 * caller is in a permission group when they holds every one of its permissions.
 *
 * <p>Define a group once, as a {@code static final String} constant whose value is the group's
 * name, with {@link Members} for members listed in code or {@link Stored} for members kept in the
 * database ({@code marlin add access}):
 *
 * <pre>{@code
 * public final class Groups {
 *     @PermissionGroup.Members({"posts:write", "posts:publish"})
 *     public static final String EDITOR = "EDITOR";
 *
 *     @PermissionGroup.Stored
 *     public static final String SUPPORT_TOOLS = "SUPPORT_TOOLS";
 * }
 *
 * @PermissionGroup(Groups.EDITOR)
 * @PermissionGroup(value = {Groups.EDITOR, Groups.SUPPORT_TOOLS}, match = ALL)
 * }</pre>
 *
 * <p>An unknown group name, or a role group named here, fails the build. With other
 * access annotations on the same route, the caller needs all of them. On a method it replaces
 * the controller's rule.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface PermissionGroup {

    /** The group names, such as {@code "EDITOR"}. */
    String[] value();

    /** {@link Match#ANY} (the default) needs one of the groups; {@link Match#ALL} needs every permission of each group. */
    Match match() default Match.ANY;

    /** Defines a permission group whose members are listed in code. Goes on a {@code static final String} constant. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.FIELD)
    @interface Members {

        /** The permissions in the group. A caller has the group when they hold all of them. */
        String[] value();
    }

    /**
     * Defines a permission group whose members are kept by the app's {@code AccessSource}, such as
     * the database with {@code marlin add access}. Goes on a {@code static final String} constant.
     */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.FIELD)
    @interface Stored {
    }
}
