package bench;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import io.quarkus.panache.common.Sort;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.hibernate.annotations.CreationTimestamp;

/** An order of the data and queries suites (ADR 0088), as a Panache active record. */
@Entity
@Table(name = "orders")
public class PurchaseOrder extends PanacheEntityBase {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(name = "customer_id")
    public int customerId;

    public String status;

    public BigDecimal total;

    @Version
    public long version;

    @CreationTimestamp
    @Column(name = "created_at")
    public Instant createdAt;

    public static List<PurchaseOrder> newest(String status) {
        return find("status", Sort.descending("createdAt", "id"), status).page(0, 50).list();
    }
}
