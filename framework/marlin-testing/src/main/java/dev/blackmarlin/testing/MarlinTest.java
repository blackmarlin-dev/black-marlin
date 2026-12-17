package dev.blackmarlin.testing;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Starts the app once for the test class, on a free port with the {@code test} profile, and
 * passes it to test methods as parameters:
 *
 * <pre>{@code
 * @MarlinTest(AppModule.class)
 * class PaymentsControllerTest {
 *
 *     @Test
 *     void createsPayments(TestClient client, PaymentsRepository repository) {
 *         assertEquals(201, client.post("/payments", Map.of("name", "First")).status());
 *         assertEquals(1, repository.findAll().size());
 *     }
 * }
 * }</pre>
 *
 * <p>Parameters can be {@link TestClient}, {@link TestApp}, {@code MarlinApp}, {@code Config},
 * or any provider: its class, or an interface exactly one provider implements. The app is shared
 * by the class's tests (and its {@code @Nested} classes), so state such as rows in a database
 * carries over between them; write tests that don't depend on running alone.
 *
 * <p>Name a feature module instead of {@code AppModule} to start only that module and what it
 * imports: a smaller, faster slice of the app. To replace providers, use
 * {@link TestApp#builder(Class)}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@ExtendWith(MarlinTestExtension.class)
public @interface MarlinTest {

    /** The module to start, usually {@code AppModule}. */
    Class<?> value();

    /** Profiles to add after {@code test}. */
    String[] profiles() default {};

    /** Config for this class's app, as {@code key=value}. */
    String[] properties() default {};
}
