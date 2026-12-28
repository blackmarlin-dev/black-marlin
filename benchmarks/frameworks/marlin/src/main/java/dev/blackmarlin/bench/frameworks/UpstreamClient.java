package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.client.HttpClient;

/** The clients suite's upstream as a declared client (ADR 0018), read from marlin.clients.upstream. */
@HttpClient("upstream")
public interface UpstreamClient {

    @Get("/json")
    BenchController.Message json();

    @Post("/orders")
    BenchController.Order order(@Body BenchController.CreateOrder order);
}
