package dev.blackmarlin.notifications;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a record as a notification type (ADR 0101). The type is the name accounts and their
 * preferences see; the processor lists every type for the settings screen and
 * {@code marlin-metadata.json}, and fails the build for two records with one type.
 *
 * <pre>{@code
 * @Notification(type = "order.shipped", description = "When an order leaves the warehouse",
 *               channels = {Channel.PUSH, Channel.EMAIL})
 * public record OrderShipped(String orderNumber, String carrier, URI tracking)
 *     implements Notifiable {
 *
 *     @Override
 *     public Content content(Locale locale) {
 *         return Content.of("Your order " + orderNumber + " is on its way")
 *             .body("Sent with " + carrier + ".")
 *             .link(tracking);
 *     }
 * }
 * }</pre>
 *
 * <p>Every notification is kept in the account's inbox; {@code channels} says where else it goes
 * unless the account turns a channel off, and {@code frequency} how often accounts may get it.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Notification {

    /** The type, such as {@code order.shipped}: lowercase words joined by dots, dashes or underscores. */
    String type();

    /** What it's about, for the settings screen, such as "When an order leaves the warehouse". */
    String description() default "";

    /** Where it goes besides the inbox, unless the account turns a channel off. */
    Channel[] channels() default {};

    /** Whether accounts may not turn it off, such as a security alert. */
    boolean required() default false;

    /** Whether it's sent during the account's quiet hours, snooze and caps too. */
    boolean urgent() default false;

    /**
     * How often accounts may get it on each channel; the first is the default. The settings screen
     * offers these, such as {@code {INSTANT, DAILY}} for comments; an urgent type starts with
     * {@code INSTANT}.
     */
    Frequency[] frequency() default {Frequency.INSTANT, Frequency.DAILY};

    /**
     * A template (ADR 0022) for the email's HTML instead of {@link Notifiable#content}, such as
     * {@code notifications/order-shipped}. It gets {@code notification}, {@code content} and
     * {@code account}.
     */
    String emailTemplate() default "";
}
