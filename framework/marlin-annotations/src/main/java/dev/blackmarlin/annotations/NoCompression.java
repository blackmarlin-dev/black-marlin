package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Sends a route's responses uncompressed, even when {@code marlin.server.compression.enabled} is
 * on. Use it where a response holds a secret, such as a CSRF token, beside text the caller sent:
 * compressing the two together lets an attacker guess the secret from response sizes (BREACH).
 *
 * <pre>{@code
 * @Get("/account")
 * @NoCompression
 * public AccountPage account(@Query String q) { ... }
 * }</pre>
 *
 * <p>On a {@code @Controller}, it covers every route in it. Responses that set a cookie are never
 * compressed, with or without it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface NoCompression {
}
