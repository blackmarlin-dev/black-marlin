package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import java.math.BigDecimal;
import java.util.UUID;

@Repository
public interface Payments extends CrudRepository<Payment, UUID> {

    long deleteByStatus(String status);

    @Query("update payments set status = :status where amount >= :over and tenant_id = :tenant")
    int markOver(BigDecimal over, String status);
}
