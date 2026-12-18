package dev.blackmarlin.bench.data.jpa;

import dev.blackmarlin.bench.data.Status;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.ScrollPosition;
import org.springframework.data.domain.Window;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaOrders extends JpaRepository<JpaOrder, UUID> {

    List<JpaOrder> findTop50ByStatusOrderByCreatedAtDescIdDesc(Status status);

    /** Keyset scrolling (Spring Data 3.1+). */
    Window<JpaOrder> findFirst50ByStatusOrderByCreatedAtDescIdDesc(Status status, ScrollPosition position);
}
