package bench;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The clients suite's routes (ADR 0088): each answers with what the upstream answered. */
@RestController
@RequestMapping("/client")
public class ClientController {

    private static final BenchController.CreateOrder ORDER = new BenchController.CreateOrder("acme",
        List.of(new BenchController.OrderLine("A-1", 2), new BenchController.OrderLine("B-7", 1)));

    private final Upstream upstream;

    public ClientController(Upstream upstream) {
        this.upstream = upstream;
    }

    @GetMapping("/json")
    public BenchController.Message json() {
        return upstream.json();
    }

    @GetMapping("/order")
    public BenchController.Order order() {
        return upstream.order(ORDER);
    }
}
