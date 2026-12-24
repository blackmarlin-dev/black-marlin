package dev.blackmarlin.webhooks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Endpoints and deliveries in this process's memory, for tests; gone when it stops. */
public final class InMemoryWebhookStore implements WebhookStore {

    private final Map<String, StoredEndpoint> endpoints = new LinkedHashMap<>();
    private final Map<String, WebhookDelivery> deliveries = new LinkedHashMap<>();

    @Override
    public synchronized void addEndpoint(StoredEndpoint endpoint) {
        endpoints.put(endpoint.id(), endpoint);
    }

    @Override
    public synchronized Optional<StoredEndpoint> endpoint(String id) {
        return Optional.ofNullable(endpoints.get(id));
    }

    @Override
    public synchronized List<StoredEndpoint> endpoints(String tenant) {
        return endpoints.values().stream().filter(e -> e.tenant().equals(tenant)).toList();
    }

    @Override
    public synchronized List<StoredEndpoint> recentEndpoints(int limit) {
        List<StoredEndpoint> all = new ArrayList<>(endpoints.values());
        all.sort(Comparator.comparing(StoredEndpoint::createdAt).reversed());
        return List.copyOf(all.subList(0, Math.min(Math.max(1, limit), all.size())));
    }

    @Override
    public synchronized void updateEndpoint(StoredEndpoint endpoint) {
        endpoints.computeIfPresent(endpoint.id(), (id, old) -> endpoint);
    }

    @Override
    public synchronized boolean deleteEndpoint(String id) {
        deliveries.values().removeIf(d -> d.endpointId().equals(id));
        return endpoints.remove(id) != null;
    }

    @Override
    public synchronized int failed(String endpointId) {
        StoredEndpoint e = endpoints.get(endpointId);
        if (e == null) {
            return 0;
        }
        StoredEndpoint updated = e.with(e.url(), e.events(), e.description(), e.enabled(), e.disabledReason(), e.failures() + 1,
            e.updatedAt());
        endpoints.put(endpointId, updated);
        return updated.failures();
    }

    @Override
    public synchronized void succeeded(String endpointId) {
        endpoints.computeIfPresent(endpointId, (id, e) -> e.failures() == 0 ? e
            : e.with(e.url(), e.events(), e.description(), e.enabled(), e.disabledReason(), 0, e.updatedAt()));
    }

    @Override
    public synchronized void addDelivery(WebhookDelivery delivery) {
        deliveries.put(delivery.id(), delivery);
    }

    @Override
    public synchronized Optional<WebhookDelivery> delivery(String id) {
        return Optional.ofNullable(deliveries.get(id));
    }

    @Override
    public synchronized void updateDelivery(WebhookDelivery delivery) {
        deliveries.computeIfPresent(delivery.id(), (id, old) -> delivery);
    }

    @Override
    public synchronized List<WebhookDelivery> deliveries(String endpointId, int limit) {
        return newest(deliveries.values().stream().filter(d -> d.endpointId().equals(endpointId)).toList(), limit);
    }

    @Override
    public synchronized List<WebhookDelivery> recentDeliveries(int limit) {
        return newest(List.copyOf(deliveries.values()), limit);
    }

    private static List<WebhookDelivery> newest(List<WebhookDelivery> found, int limit) {
        List<WebhookDelivery> sorted = new ArrayList<>(found);
        // Newest first; for deliveries made in the same instant, the one added last.
        java.util.Collections.reverse(sorted);
        sorted.sort(Comparator.comparing(WebhookDelivery::createdAt).reversed());
        return List.copyOf(sorted.subList(0, Math.min(Math.max(1, limit), sorted.size())));
    }

    @Override
    public synchronized int deleteDeliveriesBefore(Instant cutoff) {
        int before = deliveries.size();
        deliveries.values().removeIf(d -> d.createdAt().isBefore(cutoff));
        return before - deliveries.size();
    }
}
