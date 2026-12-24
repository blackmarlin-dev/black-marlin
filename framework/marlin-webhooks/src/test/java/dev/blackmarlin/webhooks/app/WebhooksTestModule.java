package dev.blackmarlin.webhooks.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Encryption;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.webhooks.DatabaseWebhookStore;
import dev.blackmarlin.webhooks.Webhooks;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Webhooks on an in-memory database with encryption keys, as `marlin add webhooks` wires them. */
@Module(providers = Handled.class, controllers = {WebhookEndpointsController.class, OrdersController.class, IncomingController.class})
public final class WebhooksTestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:webhooks-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").encryption(Encryption.random())
            .build();
        try (InputStream in = Webhooks.class.getResourceAsStream("marlin_webhooks.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^\\s*--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return db;
    }

    @Provides
    static Queues queues(Config config) {
        return Queues.builder().fromConfig(config).build();
    }

    @Provides
    static Webhooks webhooks(Db db, Queues queues, Config config) {
        return Webhooks.builder(new DatabaseWebhookStore(db), queues).fromConfig(config).build();
    }
}
