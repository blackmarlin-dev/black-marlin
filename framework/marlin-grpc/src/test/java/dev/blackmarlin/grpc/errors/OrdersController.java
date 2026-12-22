package dev.blackmarlin.grpc.errors;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;

@Controller("/orders")
@Public
public class OrdersController {

    @Get("/{id}")
    public String find(@Param String id) {
        throw new OrderNotFound(id);
    }

    @Post("/pay")
    public String pay() {
        throw new PaymentDeclined(30);
    }
}
