package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Encrypt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Json;
import dev.blackmarlin.data.Table;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** jsonb columns read as generic types: free-form settings, a list of records, an encrypted map. */
@Table("profiles")
public record Profile(@Id UUID id, @Json Map<String, Object> settings, @Json List<Order.Address> addresses,
                      @Encrypt @Json Map<String, String> secrets) {
}
