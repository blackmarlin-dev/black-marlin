package dev.blackmarlin.webhooks;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Checks a webhook's signature before the route's handler runs (ADR 0060). The value names its
 * settings under {@code marlin.webhooks.incoming}:
 *
 * <pre>{@code
 * @Public
 * @Post("/webhooks/stripe")
 * @VerifyWebhook("stripe")
 * public void stripe(@Body StripeEvent event) { ... }
 * }</pre>
 * <pre>
 * marlin.webhooks.incoming:
 *   stripe:
 *     secret: ${STRIPE_WEBHOOK_SECRET}
 * </pre>
 *
 * <p>A request with a missing or wrong signature, or a timestamp older than
 * {@code tolerance} (five minutes by default), gets 401 and the handler doesn't run. A repeat of a
 * delivery already handled gets 200 without running the handler again, so a captured request can't
 * be replayed. Schemes, set with {@code scheme} or taken from the name: {@code standard} (Standard
 * Webhooks, as Svix, Clerk and Resend send), {@code stripe}, {@code github}, {@code paystack}, and
 * {@code hmac} with your own {@code header}, {@code algorithm}, {@code encoding} and {@code prefix}.
 *
 * <p>The route must be {@code @Public}: senders don't sign in; the signature proves who sent it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface VerifyWebhook {

    /** The settings' name under {@code marlin.webhooks.incoming}, such as {@code stripe}. */
    String value();
}
