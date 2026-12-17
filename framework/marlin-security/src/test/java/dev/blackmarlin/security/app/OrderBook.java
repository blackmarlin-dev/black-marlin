package dev.blackmarlin.security.app;

import java.util.Map;
import java.util.Optional;

/** Who placed each order. */
public class OrderBook {

    private final Map<String, String> owners = Map.of("7", "ada", "8", "bob");

    public Optional<String> ownerOf(String id) {
        return Optional.ofNullable(owners.get(id));
    }
}
