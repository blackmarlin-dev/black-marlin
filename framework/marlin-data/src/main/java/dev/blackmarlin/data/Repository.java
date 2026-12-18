package dev.blackmarlin.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an interface that extends {@link CrudRepository} as a repository. Black Marlin generates
 * its implementation, {@code <Name>_Impl}, as plain JDBC code you can read; list the interface in
 * a module's {@code providers} and inject it like any provider.
 *
 * <pre>{@code
 * @Repository
 * public interface OrdersRepository extends CrudRepository<Order, UUID> {
 *     List<Order> findByStatusOrderByCreatedAtDesc(OrderStatus status);
 * }
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Repository {
}
