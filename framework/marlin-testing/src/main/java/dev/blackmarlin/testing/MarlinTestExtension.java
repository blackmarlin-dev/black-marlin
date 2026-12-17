package dev.blackmarlin.testing;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import java.util.Optional;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.platform.commons.support.AnnotationSupport;

/**
 * The JUnit 5 extension behind {@link MarlinTest}: starts one {@link TestApp} per annotated
 * class, stops it after the class, and resolves test method parameters from it.
 */
public final class MarlinTestExtension implements BeforeAllCallback, ParameterResolver {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(MarlinTestExtension.class);

    /** Called by JUnit. */
    public MarlinTestExtension() {
    }

    @Override
    public void beforeAll(ExtensionContext context) {
        if (context.getStore(NAMESPACE).get(TestApp.class, TestApp.class) != null) {
            return; // a @Nested class shares its outer class's app
        }
        MarlinTest settings = find(context.getRequiredTestClass()).orElseThrow(() -> new IllegalStateException(
            context.getRequiredTestClass().getSimpleName() + " uses MarlinTestExtension without @MarlinTest. Annotate it"
                + " with @MarlinTest(AppModule.class)."));
        TestApp.Builder builder = TestApp.builder(settings.value()).profiles(settings.profiles());
        for (String property : settings.properties()) {
            int eq = property.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("@MarlinTest property '" + property + "' needs the form key=value,"
                    + " for example payments.currency=EUR.");
            }
            builder.property(property.substring(0, eq).trim(), property.substring(eq + 1).trim());
        }
        context.getStore(NAMESPACE).put(TestApp.class, builder.start());
    }

    /** {@code @WithUser} on the test method, else on its class or an enclosing class. */
    private static Optional<WithUser> withUser(ExtensionContext context) {
        Optional<WithUser> own = context.getTestMethod().flatMap(m -> AnnotationSupport.findAnnotation(m, WithUser.class));
        if (own.isPresent()) {
            return own;
        }
        for (Class<?> c = context.getRequiredTestClass(); c != null; c = c.getEnclosingClass()) {
            Optional<WithUser> found = AnnotationSupport.findAnnotation(c, WithUser.class);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private static Optional<MarlinTest> find(Class<?> testClass) {
        for (Class<?> c = testClass; c != null; c = c.getEnclosingClass()) {
            Optional<MarlinTest> found = AnnotationSupport.findAnnotation(c, MarlinTest.class);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        TestApp app = context.getStore(NAMESPACE).get(TestApp.class, TestApp.class);
        if (app == null) {
            return false;
        }
        Class<?> type = parameter.getParameter().getType();
        return type == TestApp.class || type == TestClient.class || type == MarlinApp.class || type == Config.class
            || TestApp.find(app.app(), type).isPresent();
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        TestApp app = context.getStore(NAMESPACE).get(TestApp.class, TestApp.class);
        Class<?> type = parameter.getParameter().getType();
        if (type == TestApp.class) {
            return app;
        }
        if (type == TestClient.class) {
            return withUser(context).map(u -> app.client().as(TestUser.of(u.subject()).roles(u.roles())
                .permissions(u.permissions()))).orElse(app.client());
        }
        if (type == MarlinApp.class) {
            return app.app();
        }
        if (type == Config.class) {
            return app.app().config();
        }
        return TestApp.find(app.app(), type).orElseThrow(() -> new ParameterResolutionException(
            "No provider for " + type.getName() + " in this app."));
    }
}
