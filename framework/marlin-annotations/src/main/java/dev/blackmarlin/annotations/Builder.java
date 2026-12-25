package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Generates a builder for a record at build time, as readable source next to it (ADR 0067):
 *
 * <pre>{@code
 * @Builder
 * public record Order(UUID id, String customer, Status status) {}
 *
 * Order order = OrderBuilder.builder().customer("Ada").status(Status.NEW).build();
 * Order copy = OrderBuilder.from(order).status(Status.PAID).build();
 * }</pre>
 *
 * <p>{@code build()} calls the canonical constructor, so the record's compact constructor still
 * checks values and fills defaults. A {@code @NotNull} component left unset fails {@code build()};
 * lists, sets and maps left unset are empty. A record nested in {@code Shop} gets
 * {@code ShopOrderBuilder}. Add it with {@code marlin g builder Order}. See also {@link With}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Builder {}
