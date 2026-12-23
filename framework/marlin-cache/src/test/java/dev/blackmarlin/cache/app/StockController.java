package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Changes;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Reads;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Public routes that read and change stock, for live changes. */
@Public
@Controller
public class StockController {

    private final Catalogue catalogue;
    private final List<String> items = new CopyOnWriteArrayList<>();

    public StockController(Catalogue catalogue) {
        this.catalogue = catalogue;
    }

    @Get("/items")
    @Reads("stock")
    public List<String> items() {
        return items;
    }

    /** A new item's name. */
    public record NewItem(String name) {
    }

    @Post("/items")
    @Changes("stock")
    public List<String> add(@Body NewItem item) {
        if (item.name() == null || item.name().isBlank()) {
            throw HttpStatusException.badRequest("Name the item.");
        }
        items.add(item.name());
        return items;
    }

    @Get("/products/{id}")
    @Reads("products")
    public Product product(@Param long id) {
        return catalogue.product(id);
    }
}
