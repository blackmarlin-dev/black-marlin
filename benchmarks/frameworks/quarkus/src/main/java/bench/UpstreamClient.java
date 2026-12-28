package bench;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/** The clients suite's upstream as a Quarkus REST Client, read from quarkus.rest-client.upstream. */
@RegisterRestClient(configKey = "upstream")
public interface UpstreamClient {

    @GET
    @Path("/json")
    BenchResource.Message json();

    @POST
    @Path("/orders")
    BenchResource.Order order(BenchResource.CreateOrder order);
}
