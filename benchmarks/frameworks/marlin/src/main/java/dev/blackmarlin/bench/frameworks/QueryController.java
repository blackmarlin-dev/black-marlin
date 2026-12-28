package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import java.util.List;

/** The queries suite's routes (ADR 0088), through the builder the app was started with. */
@Controller("/query")
@Public
public class QueryController {

    private final OrderQueries queries;

    public QueryController(OrderQueries queries) {
        this.queries = queries;
    }

    @Get("/orders")
    public List<PurchaseOrders.PaidOrder> paidOrders(@Query String country) {
        return queries.paidOrders(country);
    }

    @Get("/report")
    public List<PurchaseOrders.CustomerSpend> report(@Query String country) {
        return queries.report(country);
    }
}
