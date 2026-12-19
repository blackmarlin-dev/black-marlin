package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The caller must have signed in with a second factor, such as a code from an authenticator app,
 * on top of the route's {@link Authenticated}, {@link Roles} or {@link Permission} rule:
 *
 * <pre>{@code
 * @Post("/payout-account")
 * @Permission("payouts:edit")
 * @SecondFactor(within = "PT10M")
 * public void changePayoutAccount(@Body PayoutAccount account) { ... }
 * }</pre>
 *
 * <p>The caller's {@code amr} claim must include {@code mfa}, as marlin-accounts and most
 * identity providers set it. With {@code within}, the sign-in (its {@code auth_time}) must also
 * be that recent, so a caller signed in hours ago confirms a code again ("step-up"). Callers
 * without it get 401 with {@code WWW-Authenticate: Bearer error="insufficient_user_authentication"}
 * (RFC 9470); callers without the route's roles or permissions still get 403 first.
 *
 * <p>On a controller it covers every route; a route's own {@code @SecondFactor} replaces it.
 * It can't go on {@link Public} routes.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface SecondFactor {

    /** How recent the second factor must be, as an ISO-8601 duration such as {@code PT10M}; empty for any time. */
    String within() default "";
}
