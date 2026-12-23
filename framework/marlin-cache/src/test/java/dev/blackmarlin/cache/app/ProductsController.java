package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;

/** Answers with cached products, for their ETags. */
@Public
@Controller
public class ProductsController {

    private final Catalogue catalogue;

    public ProductsController(Catalogue catalogue) {
        this.catalogue = catalogue;
    }

    @Get("/products/{id}")
    public Product product(@Param long id) {
        return catalogue.product(id);
    }
}
