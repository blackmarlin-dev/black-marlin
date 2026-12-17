package dev.blackmarlin.access;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.spi.Broadcast;
import dev.blackmarlin.data.Db;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Two instances of an app on one database: a change on one clears the other's cache through the Broadcast. */
class SharedCacheTest {

    private static Db database() throws Exception {
        Db db = Db.builder().url("jdbc:h2:mem:shared-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = DatabaseAccessSource.class.getResourceAsStream("marlin_access.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        }
        return db;
    }

    private static DatabaseAccessSource instance(Db db) {
        return DatabaseAccessSource.builder(db).cacheTtl(Duration.ofHours(1)).syncNames(false).names(new AccessNames(
            Set.of(), Set.of(), java.util.Map.of())).build();
    }

    @Test
    void aRevokedRoleStopsWorkingOnEveryInstanceAtOnce() throws Exception {
        Db db = database();
        Broadcast shared = Broadcast.local();
        DatabaseAccessSource first = instance(db);
        DatabaseAccessSource second = instance(db);
        first.connect(shared);
        second.connect(shared);
        Principal ada = Principal.of("ada");

        first.admin().grantRole("ada", "ADMIN");
        assertEquals(Set.of("ADMIN"), second.resolve(ada).roles(), "second instance caches ADMIN for an hour");
        first.admin().revokeRole("ada", "ADMIN");
        assertEquals(Set.of(), second.resolve(ada).roles(), "the revocation reached it at once");
    }

    @Test
    void withoutABroadcastOtherInstancesWaitForTheirCache() throws Exception {
        Db db = database();
        DatabaseAccessSource first = instance(db);
        DatabaseAccessSource second = instance(db);
        first.admin().grantRole("bob", "ADMIN");
        assertEquals(Set.of("ADMIN"), second.resolve(Principal.of("bob")).roles());
        first.admin().revokeRole("bob", "ADMIN");
        assertEquals(Set.of("ADMIN"), second.resolve(Principal.of("bob")).roles(), "stale until the cache TTL");
    }

    @Test
    void aGapClearsTheCache() throws Exception {
        Db db = database();
        DatabaseAccessSource first = instance(db);
        DatabaseAccessSource second = instance(db);
        Broadcast.Listener[] heard = new Broadcast.Listener[1];
        second.connect(new Broadcast() {
            @Override
            public void publish(String channel, String message) {
            }

            @Override
            public void subscribe(String channel, Listener listener) {
                heard[0] = listener;
            }
        });
        first.admin().grantRole("cy", "ADMIN");
        assertEquals(Set.of("ADMIN"), second.resolve(Principal.of("cy")).roles());
        first.admin().revokeRole("cy", "ADMIN");       // the message is lost...
        heard[0].onGap();                              // ...and the reconnect says so
        assertEquals(Set.of(), second.resolve(Principal.of("cy")).roles());
    }
}
