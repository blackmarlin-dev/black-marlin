package bench;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The data suite's routes (ADR 0088), through Spring Data JPA as Spring's guides show. */
@RestController
@RequestMapping("/data")
public class DataController {

    public record NewOrder(@Positive int customerId, @NotNull @Positive BigDecimal total) {
    }

    private final PurchaseOrders orders;

    public DataController(PurchaseOrders orders) {
        this.orders = orders;
    }

    @GetMapping("/order")
    public PurchaseOrder find() {
        return orders.findById(randomId()).orElseThrow();
    }

    @GetMapping("/orders")
    public List<PurchaseOrder> newest(@RequestParam String status) {
        return orders.findTop50ByStatusOrderByCreatedAtDescIdDesc(status);
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public PurchaseOrder create(@Valid @RequestBody NewOrder order) {
        return orders.save(new PurchaseOrder(order.customerId(), "NEW", order.total()));
    }

    /** Reads an order and writes it back with a new total, checked against its version. */
    @PutMapping("/order")
    @Transactional
    public PurchaseOrder update() {
        PurchaseOrder order = orders.findById(randomId()).orElseThrow();
        order.setTotal(BigDecimal.valueOf(ThreadLocalRandom.current().nextInt(1, 100_000), 2));
        return orders.saveAndFlush(order);
    }

    private static long randomId() {
        return ThreadLocalRandom.current().nextLong(1, 100_001);
    }
}
