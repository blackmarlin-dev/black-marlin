package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Generates withers for a record at build time (ADR 0067): {@code order.withStatus(PAID)} returns
 * a copy with one component changed. Records have no setters; withers are their equivalent.
 *
 * <pre>{@code
 * @With
 * public record Order(UUID id, String customer, Status status) implements OrderWith {}
 * }</pre>
 *
 * <p>The withers live in the generated interface {@code OrderWith}, which the record must
 * implement, since a build step can't add methods to a record; the build fails with the clause to
 * add if it's missing. {@code marlin g with Order} writes the annotation and the clause. With
 * {@link Builder} as well, the interface also has {@code toBuilder()}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface With {}
