package bench;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.util.List;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/** The clients suite's routes (ADR 0088): each answers with what the upstream answered. */
@Path("/client")
public class ClientResource {

    private static final BenchResource.CreateOrder ORDER = new BenchResource.CreateOrder("acme",
        List.of(new BenchResource.OrderLine("A-1", 2), new BenchResource.OrderLine("B-7", 1)));

    @RestClient
    UpstreamClient upstream;

    @GET
    @Path("json")
    public BenchResource.Message json() {
        return upstream.json();
    }

    @GET
    @Path("order")
    public BenchResource.Order order() {
        return upstream.order(ORDER);
    }
}
