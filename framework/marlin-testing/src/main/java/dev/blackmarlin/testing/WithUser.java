package dev.blackmarlin.testing;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signs in a test caller for the {@link TestClient} a {@link MarlinTest} method receives. On a
 * method it applies to that test; on a class, to every test without its own.
 *
 * <pre>{@code
 * @Test
 * @WithUser(subject = "ada", roles = "ADMIN")
 * void adminsCanDelete(TestClient client) {
 *     assertEquals(204, client.delete("/orders/7").status());
 * }
 * }</pre>
 *
 * <p>For several callers in one test, use {@code client.as(TestUser.of("bob"))}.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface WithUser {

    /** The caller's id. */
    String subject() default "test-user";

    String[] roles() default {};

    String[] permissions() default {};
}
