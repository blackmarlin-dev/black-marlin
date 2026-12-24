package dev.blackmarlin.webhooks;

import dev.blackmarlin.data.Columns;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Endpoints and deliveries in {@code marlin_webhook_endpoints} and {@code marlin_webhook_deliveries}
 * (see {@code marlin_webhooks.sql}). Signing secrets are encrypted with the {@code marlin.encryption}
 * keys, so a copy of the table can't sign a delivery.
 */
public final class DatabaseWebhookStore implements WebhookStore {

    private static final String SECRET = "marlin_webhook_endpoints.secret";
    private static final String PREVIOUS_SECRET = "marlin_webhook_endpoints.previous_secret";
    private static final String ENDPOINT = "id, tenant, url, events, description, secret, previous_secret, previous_secret_until, enabled,"
        + " disabled_reason, failures, created_at, updated_at";
    private static final String DELIVERY = "id, endpoint_id, tenant, event, payload, status, attempts, response_status, response_body,"
        + " error, created_at, last_attempt_at";

    private final Db db;

    public DatabaseWebhookStore(Db db) {
        this.db = db;
    }

    @Override
    public void addEndpoint(StoredEndpoint e) {
        db.update("insert into marlin_webhook_endpoints (" + ENDPOINT + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            e.id(), e.tenant(), e.url(), String.join(",", e.events()), e.description(), Sql.encrypt(e.secret(), SECRET),
            e.previousSecret() == null ? null : Sql.encrypt(e.previousSecret(), PREVIOUS_SECRET), at(e.previousSecretUntil()),
            e.enabled(), e.disabledReason(), e.failures(), at(e.createdAt()), at(e.updatedAt()));
    }

    @Override
    public Optional<StoredEndpoint> endpoint(String id) {
        return db.queryOne("select " + ENDPOINT + " from marlin_webhook_endpoints where id = ?", DatabaseWebhookStore::endpoint, id);
    }

    @Override
    public List<StoredEndpoint> endpoints(String tenant) {
        return db.query("select " + ENDPOINT + " from marlin_webhook_endpoints where tenant = ? order by created_at, id",
            DatabaseWebhookStore::endpoint, tenant);
    }

    @Override
    public List<StoredEndpoint> recentEndpoints(int limit) {
        return db.query("select " + ENDPOINT + " from marlin_webhook_endpoints order by created_at desc fetch first " + Math.max(1, limit)
            + " rows only", DatabaseWebhookStore::endpoint);
    }

    @Override
    public void updateEndpoint(StoredEndpoint e) {
        db.update("update marlin_webhook_endpoints set url = ?, events = ?, description = ?, secret = ?, previous_secret = ?,"
                + " previous_secret_until = ?, enabled = ?, disabled_reason = ?, failures = ?, updated_at = ? where id = ?",
            e.url(), String.join(",", e.events()), e.description(), Sql.encrypt(e.secret(), SECRET),
            e.previousSecret() == null ? null : Sql.encrypt(e.previousSecret(), PREVIOUS_SECRET), at(e.previousSecretUntil()),
            e.enabled(), e.disabledReason(), e.failures(), at(e.updatedAt()), e.id());
    }

    @Override
    public boolean deleteEndpoint(String id) {
        // Not left to the foreign key's cascade, so a database without it keeps no orphans.
        db.update("delete from marlin_webhook_deliveries where endpoint_id = ?", id);
        return db.update("delete from marlin_webhook_endpoints where id = ?", id) > 0;
    }

    @Override
    public int failed(String endpointId) {
        db.update("update marlin_webhook_endpoints set failures = failures + 1 where id = ?", endpointId);
        return db.queryOne("select failures from marlin_webhook_endpoints where id = ?", row -> row.getInt("failures"), endpointId)
            .orElse(0);
    }

    @Override
    public void succeeded(String endpointId) {
        db.update("update marlin_webhook_endpoints set failures = 0 where id = ? and failures <> 0", endpointId);
    }

    @Override
    public void addDelivery(WebhookDelivery d) {
        db.update("insert into marlin_webhook_deliveries (" + DELIVERY + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            d.id(), d.endpointId(), d.tenant(), d.event(), d.payload(), status(d.status()), d.attempts(), d.responseStatus(),
            d.responseBody(), d.error(), at(d.createdAt()), at(d.lastAttemptAt()));
    }

    @Override
    public Optional<WebhookDelivery> delivery(String id) {
        return db.queryOne("select " + DELIVERY + " from marlin_webhook_deliveries where id = ?", DatabaseWebhookStore::delivery, id);
    }

    @Override
    public void updateDelivery(WebhookDelivery d) {
        db.update("update marlin_webhook_deliveries set status = ?, attempts = ?, response_status = ?, response_body = ?, error = ?,"
                + " last_attempt_at = ? where id = ?",
            status(d.status()), d.attempts(), d.responseStatus(), d.responseBody(), d.error(), at(d.lastAttemptAt()), d.id());
    }

    @Override
    public List<WebhookDelivery> deliveries(String endpointId, int limit) {
        return db.query("select " + DELIVERY + " from marlin_webhook_deliveries where endpoint_id = ? order by created_at desc, id desc"
            + " fetch first " + Math.max(1, limit) + " rows only", DatabaseWebhookStore::delivery, endpointId);
    }

    @Override
    public List<WebhookDelivery> recentDeliveries(int limit) {
        return db.query("select " + DELIVERY + " from marlin_webhook_deliveries order by created_at desc, id desc fetch first "
            + Math.max(1, limit) + " rows only", DatabaseWebhookStore::delivery);
    }

    @Override
    public int deleteDeliveriesBefore(Instant cutoff) {
        return db.update("delete from marlin_webhook_deliveries where created_at < ?", at(cutoff));
    }

    private static String status(WebhookDelivery.Status status) {
        return status.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant read(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static StoredEndpoint endpoint(ResultSet row) throws SQLException {
        String events = row.getString("events");
        return new StoredEndpoint(row.getString("id"), row.getString("tenant"), row.getString("url"),
            events.isEmpty() ? List.of() : Arrays.asList(events.split(",")), row.getString("description"),
            Columns.decryptString(row, "secret", SECRET), Columns.decryptString(row, "previous_secret", PREVIOUS_SECRET),
            read(row, "previous_secret_until"), row.getBoolean("enabled"), row.getString("disabled_reason"), row.getInt("failures"),
            read(row, "created_at"), read(row, "updated_at"));
    }

    private static WebhookDelivery delivery(ResultSet row) throws SQLException {
        int responseStatus = row.getInt("response_status");
        Integer status = row.wasNull() ? null : responseStatus;
        return new WebhookDelivery(row.getString("id"), row.getString("endpoint_id"), row.getString("tenant"), row.getString("event"),
            row.getString("payload"), WebhookDelivery.Status.valueOf(row.getString("status").toUpperCase(java.util.Locale.ROOT)),
            row.getInt("attempts"), status, row.getString("response_body"), row.getString("error"), read(row, "created_at"),
            read(row, "last_attempt_at"));
    }
}
