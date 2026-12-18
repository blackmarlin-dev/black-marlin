package bench;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** The five routes every app in benchmarks/frameworks serves, written the way Quarkus's guides show. */
@Path("/")
public class BenchResource {

    public record Message(String message) {
    }

    public record OrderLine(@NotBlank String sku, @Positive int quantity) {
    }

    public record CreateOrder(@NotBlank @Size(max = 64) String customer, @Size(min = 1, max = 50) List<@Valid OrderLine> lines) {
    }

    public record Order(UUID id, String customer, int items) {
    }

    @GET
    @Path("plaintext")
    @Produces(MediaType.TEXT_PLAIN)
    public String plaintext() {
        return "Hello, World!";
    }

    @GET
    @Path("json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @POST
    @Path("orders")
    public Response create(@Valid CreateOrder request) {
        return Response.status(201).entity(new Order(UUID.randomUUID(), request.customer(), request.lines().size())).build();
    }

    @GET
    @Path("db")
    public World db() {
        return World.findById(randomId());
    }

    @GET
    @Path("queries")
    public List<World> queries(@QueryParam("count") Integer count) {
        int n = count == null ? 1 : Math.clamp(count, 1, 500);
        List<World> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            result.add(World.findById(randomId()));
        }
        return result;
    }

    private static int randomId() {
        return ThreadLocalRandom.current().nextInt(1, 10_001);
    }
}
