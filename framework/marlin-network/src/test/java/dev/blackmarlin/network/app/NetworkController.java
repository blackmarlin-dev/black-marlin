package dev.blackmarlin.network.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.client.Network;
import dev.blackmarlin.core.client.NetworkContext;
import dev.blackmarlin.network.Networks;
import dev.blackmarlin.network.Sighting;
import java.util.List;

/** What business logic sees, and the signed-in caller's sightings. */
@Controller("/network")
public class NetworkController {

    private final NetworkContext network;
    private final Networks networks;

    public NetworkController(NetworkContext network, Networks networks) {
        this.network = network;
        this.networks = networks;
    }

    @Get
    @Authenticated
    public Network current() {
        return network.current();
    }

    @Get("/anonymous")
    @Public
    public Network anonymous() {
        return network.current();
    }

    @Get("/sightings")
    @Authenticated
    public List<Sighting> sightings(@CurrentUser Principal caller) {
        return networks.sightings(caller.subject());
    }
}
