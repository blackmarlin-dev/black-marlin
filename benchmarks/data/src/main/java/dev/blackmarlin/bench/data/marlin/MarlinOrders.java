package dev.blackmarlin.bench.data.marlin;

import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public interface MarlinOrders extends CrudRepository<MarlinOrder, UUID> {

    List<MarlinOrder> findTop50ByStatusOrderByCreatedAtDescIdDesc(Status status);
}
