package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.core.json.Mask;
import java.util.UUID;

/** Customers decrypted from the table, then masked on the way out unless the caller may see them. */
@Authenticated
@Controller("/customers")
public class CustomersController {

    public record CustomerView(UUID id, String name, @Mask(keepLast = 2, unless = "customers.read-pii") String taxId) {
    }

    private final Customers customers;

    public CustomersController(Customers customers) {
        this.customers = customers;
    }

    @Get("/{id}")
    public CustomerView get(@Param UUID id) {
        Customer customer = customers.getById(id);
        return new CustomerView(customer.id(), customer.name(), customer.taxId());
    }
}
