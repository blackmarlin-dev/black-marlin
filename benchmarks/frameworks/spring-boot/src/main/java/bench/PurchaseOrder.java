package bench;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/** An order of the data and queries suites (ADR 0088). The database gives new rows their id. */
@Entity
@Table(name = "orders")
public class PurchaseOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "customer_id")
    private int customerId;

    private String status;

    private BigDecimal total;

    @Version
    private long version;

    @CreationTimestamp
    @Column(name = "created_at")
    private Instant createdAt;

    protected PurchaseOrder() {
    }

    public PurchaseOrder(int customerId, String status, BigDecimal total) {
        this.customerId = customerId;
        this.status = status;
        this.total = total;
    }

    public Long getId() {
        return id;
    }

    public int getCustomerId() {
        return customerId;
    }

    public String getStatus() {
        return status;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public void setTotal(BigDecimal total) {
        this.total = total;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
