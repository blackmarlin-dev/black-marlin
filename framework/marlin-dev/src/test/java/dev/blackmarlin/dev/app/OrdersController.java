package dev.blackmarlin.dev.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Logs at each level; order ids divisible by 13 fail. */
@Controller("/orders")
public class OrdersController {

    private static final Logger LOG = LoggerFactory.getLogger(OrdersController.class);

    private final Prices prices;
    private final Db db;

    public OrdersController(Prices prices, Db db) {
        this.prices = prices;
        this.db = db;
    }

    @Public
    @Get("/{id}")
    public String order(@Param("id") long id) throws OrderNotFound {
        LOG.debug("Looking up order {}", id);
        long price = prices.price(id % 5);
        db.queryOne("select 1", rs -> rs.getInt(1));
        if (id % 13 == 0) {
            IllegalStateException cause = new IllegalStateException("Order " + id + " has no customer");
            LOG.atError().addKeyValue("order", id).setCause(cause).log("Couldn't load the order");
            throw new HttpStatusException(500, "order " + id + " failed", cause);
        }
        if (id % 4 == 0) {
            LOG.atWarn().addKeyValue("order", id).addKeyValue("price", price).log("Order is waiting for payment");
        } else {
            LOG.atInfo().addKeyValue("order", id).log("Loaded order");
        }
        return "order " + id + " costs " + price;
    }
}
