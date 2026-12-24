package {{basePkg}}.webhooks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.webhooks.DatabaseWebhookStore;
import dev.blackmarlin.webhooks.Webhooks;
{{moduleImports}}
/**
 * Webhooks the app sends (ADR 0060): inject Webhooks and call webhooks.send("order.paid", data).
 * Every endpoint that receives the event gets a POST signed with the Standard Webhooks headers,
 * through the webhooks queue, retried with backoff. WebhookEndpointsController lets subscribers
 * add endpoints, rotate secrets, see deliveries and redeliver. Endpoints and deliveries are in
 * marlin_webhook_endpoints and marlin_webhook_deliveries; secrets are encrypted with the
 * marlin.encryption keys. Added by `marlin add webhooks`.
 */
@Module(imports = {{{dbModule}}.class, {{queueModule}}.class}, controllers = WebhookEndpointsController.class, exports = Webhooks.class)
public final class WebhooksModule {

    /** With tenancy, add .tenant(tenants::current) so each tenant has its own endpoints. */
    @Provides
    static Webhooks webhooks(Db db, Queues queues, Config config) {
        return Webhooks.builder(new DatabaseWebhookStore(db), queues).fromConfig(config).build();
    }
}
