package dev.blackmarlin.webhooks.app;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Patch;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.webhooks.WebhookDelivery;
import dev.blackmarlin.webhooks.WebhookEndpoint;
import dev.blackmarlin.webhooks.Webhooks;
import java.util.List;

/**
 * The webhook endpoints subscribers add, their secrets and their deliveries. Change @Roles to whoever
 * manages webhooks in your app. A copy of the controller `marlin add webhooks` writes.
 */
@Roles("admin")
@Controller("/webhooks")
public class WebhookEndpointsController {

    private final Webhooks webhooks;

    public WebhookEndpointsController(Webhooks webhooks) {
        this.webhooks = webhooks;
    }

    @Get("/endpoints")
    public List<WebhookEndpoint> endpoints() {
        return webhooks.endpoints();
    }

    /** Adds an endpoint. The answer holds its signing secret, which is never shown again. */
    @Post("/endpoints")
    @Status(201)
    public WebhookEndpoint.WithSecret create(@Body WebhookEndpoint.New endpoint) {
        return webhooks.create(endpoint);
    }

    @Get("/endpoints/{id}")
    public WebhookEndpoint endpoint(@Param String id) {
        return webhooks.endpoint(id).orElseThrow(() -> HttpStatusException.notFound("There's no webhook endpoint " + id + "."));
    }

    /** Changes the URL, events or description; {"enabled": true} turns a disabled endpoint back on. */
    @Patch("/endpoints/{id}")
    public WebhookEndpoint update(@Param String id, @Body WebhookEndpoint.Change change) {
        return webhooks.update(id, change);
    }

    @Delete("/endpoints/{id}")
    @Status(204)
    public void delete(@Param String id) {
        if (!webhooks.delete(id)) {
            throw HttpStatusException.notFound("There's no webhook endpoint " + id + ".");
        }
    }

    /** A new secret; the old one keeps signing for marlin.webhooks.rotation-overlap, so the subscriber can switch. */
    @Post("/endpoints/{id}/rotate-secret")
    public WebhookEndpoint.WithSecret rotateSecret(@Param String id) {
        return webhooks.rotateSecret(id);
    }

    /** The endpoint's deliveries, newest first: the latest 50, or ?limit= up to 500. */
    @Get("/endpoints/{id}/deliveries")
    public List<WebhookDelivery> deliveries(@Param String id, @Query Integer limit) {
        return webhooks.deliveries(id, limit == null ? 50 : limit);
    }

    /** Sends a delivery again, with the same webhook-id. */
    @Post("/deliveries/{id}/redeliver")
    @Status(202)
    public WebhookDelivery redeliver(@Param String id) {
        return webhooks.redeliver(id);
    }
}
