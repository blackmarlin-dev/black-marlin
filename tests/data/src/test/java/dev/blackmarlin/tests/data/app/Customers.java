package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.CrudRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface Customers extends CrudRepository<Customer, UUID> {

    Optional<Customer> findByTaxId(String taxId);

    List<Customer> findByBankIsNotNull();
}
