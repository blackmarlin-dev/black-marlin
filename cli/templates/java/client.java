package {{pkg}};

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.client.HttpClient;
import java.util.List;
import java.util.Optional;

/**
 * Calls the {{name}} service. The build writes {{Name}}Client_Client, which the module creates
 * from marlin.clients.{{key}} in application.yml; inject {{Name}}Client where you need it.
 *
 * <p>Replace the example calls with the service's own. Each method is a @Get, @Post, @Put,
 * @Patch or @Delete, and each parameter a @Param (path), @Query, @Header or @Body. Failed calls
 * throw HttpCallException; Optional answers are empty on 404.
 */
@HttpClient("{{key}}")
public interface {{Name}}Client {

    record Item(String id, String name) {
    }

    record NewItem(String name) {
    }

    @Get("/items")
    List<Item> list(@Query int limit);

    @Get("/items/{id}")
    Optional<Item> find(@Param String id);

    @Post("/items")
    Item create(@Body NewItem item);
}
