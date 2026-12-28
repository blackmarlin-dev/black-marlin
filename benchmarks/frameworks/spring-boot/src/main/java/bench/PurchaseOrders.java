package bench;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PurchaseOrders extends JpaRepository<PurchaseOrder, Long> {

    List<PurchaseOrder> findTop50ByStatusOrderByCreatedAtDescIdDesc(String status);
}
