package dev.blackmarlin.core.access;

/**
 * An access check that needs the request's data, such as "the caller owns this order". Name it in
 * {@code @Permission(rule = ...)}; the processor passes the route parameter whose type is
 * {@code T}, after binding and validation, and answers 403 when it returns false.
 *
 * <pre>{@code
 * public final class CanViewOrder implements Rule<UUID> {
 *     private final OrdersRepository orders;
 *
 *     public CanViewOrder(OrdersRepository orders) {
 *         this.orders = orders;
 *     }
 *
 *     public boolean allows(Principal caller, UUID orderId) {
 *         return orders.ownerOf(orderId).map(caller.subject()::equals).orElse(false);
 *     }
 * }
 *
 * @Get("/{id}")
 * @Permission(value = "orders:read-any", rule = CanViewOrder.class, match = ANY)
 * public Order get(@Param UUID id) { ... }
 * }</pre>
 *
 * <p>Add a rule to a module's providers to inject its dependencies; a rule with a public
 * no-argument constructor needs no provider. Declare {@code T} directly ({@code implements
 * Rule<UUID>}), so the processor can find the parameter at build time. Use {@code Rule<Context>}
 * for a rule that reads the request itself.
 *
 * @param <T> the route parameter the rule reads
 */
@FunctionalInterface
public interface Rule<T> {

    /** True when {@code caller} may go ahead with {@code value}. */
    boolean allows(Principal caller, T value) throws Exception;
}
