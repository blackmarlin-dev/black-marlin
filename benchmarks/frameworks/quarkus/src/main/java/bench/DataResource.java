package bench;

import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** The data suite's routes (ADR 0088), through Hibernate ORM with Panache as Quarkus's guides show. */
@Path("/data")
public class DataResource {

    public record NewOrder(@Positive int customerId, @NotNull @Positive BigDecimal total) {
    }

    @GET
    @Path("order")
    public PurchaseOrder find() {
        return PurchaseOrder.findById(randomId());
    }

    @GET
    @Path("orders")
    public List<PurchaseOrder> newest(@QueryParam("status") String status) {
        return PurchaseOrder.newest(status);
    }

    @POST
    @Path("orders")
    @Transactional
    public Response create(@Valid NewOrder request) {
        PurchaseOrder order = new PurchaseOrder();
        order.customerId = request.customerId();
        order.status = "NEW";
        order.total = request.total();
        order.persistAndFlush();
        return Response.status(201).entity(order).build();
    }

    /** Reads an order and writes it back with a new total, checked against its version. */
    @PUT
    @Path("order")
    @Transactional
    public PurchaseOrder update() {
        PurchaseOrder order = PurchaseOrder.findById(randomId());
        order.total = BigDecimal.valueOf(ThreadLocalRandom.current().nextInt(1, 100_000), 2);
        order.flush();
        return order;
    }

    private static long randomId() {
        return ThreadLocalRandom.current().nextLong(1, 100_001);
    }
}
