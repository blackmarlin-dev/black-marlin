package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import java.util.List;

/** The clients suite's routes (ADR 0088): each answers with what the upstream answered. */
@Controller("/client")
@Public
public class ClientController {

    private static final BenchController.CreateOrder ORDER = new BenchController.CreateOrder("acme",
        List.of(new BenchController.OrderLine("A-1", 2), new BenchController.OrderLine("B-7", 1)));

    private final Upstream upstream;

    public ClientController(Upstream upstream) {
        this.upstream = upstream;
    }

    @Get("/json")
    public BenchController.Message json() {
        return upstream.json();
    }

    @Get("/order")
    public BenchController.Order order() {
        return upstream.order(ORDER);
    }
}
