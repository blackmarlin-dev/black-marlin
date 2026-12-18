package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Reads a record from the config keys under a prefix. The processor generates
 * {@code <Record>_Config}, and any provider can ask for the record in its constructor; no module
 * lists it.
 *
 * <pre>{@code
 * @Config("payments")
 * public record PaymentsConfig(URI gatewayUrl, @Default("10s") Duration timeout, Optional<String> region) {}
 * }</pre>
 *
 * <p>Each component is the key {@code <prefix>.<component in kebab case>}: {@code gatewayUrl} is
 * {@code payments.gateway-url}, which the environment variable {@code PAYMENTS_GATEWAY_URL} also
 * sets. Components are required unless they're {@code Optional}, a collection, a nested record or
 * have a {@link Default}. Startup fails with every missing, invalid or unknown key under the
 * prefix.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Config {

    /**
     * The key prefix: lowercase words separated by dots or hyphens, such as {@code payments} or
     * {@code shop.checkout}.
     *
     * @return the prefix
     */
    String value();
}
