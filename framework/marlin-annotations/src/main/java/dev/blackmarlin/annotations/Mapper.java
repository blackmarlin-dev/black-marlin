package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Generates a record mapper at build time (ADR 0091): each abstract method becomes a constructor
 * call, written out in {@code OrderMapper_Impl}, with no reflection.
 *
 * <pre>{@code
 * @Mapper
 * public interface OrderMapper {
 *
 *     OrderDto toDto(Order order);
 *
 *     List<OrderDto> toDtos(List<Order> orders);
 *
 *     @Mapping(target = "customerName", from = "customer.name")
 *     Order toEntity(NewOrder request, UUID id, Instant createdAt);
 *
 *     Order update(Order existing, OrderPatch patch);
 * }
 * }</pre>
 *
 * <p>Components are matched by name: from a parameter of that name, or from the component of
 * that name in a record parameter. A component nothing fills fails the build. A method whose
 * first parameter is null returns null. A method taking a record and a patch of the same record's
 * type returns the record with the patch's non-null (or present) components applied.
 *
 * <p>List it in a module's {@code providers} to inject it, or create it with
 * {@code new OrderMapper_Impl()}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Mapper {

    /** What a component of a source record that nothing reads is: fine, or a build error. */
    Unread unread() default Unread.IGNORE;

    /**
     * Other mappers whose methods this one calls for records inside records, such as
     * {@code uses = AddressMapper.class} for an order's address. Each is a {@code @Mapper}
     * interface; mappers can't use each other in a cycle.
     */
    Class<?>[] uses() default {};

    /** For {@link #unread()}. */
    enum Unread {
        /** Leaving source components out is fine, as for a DTO smaller than its entity. */
        IGNORE,
        /** Every component of every source record must be read, for mappers that carry everything. */
        ERROR
    }
}
