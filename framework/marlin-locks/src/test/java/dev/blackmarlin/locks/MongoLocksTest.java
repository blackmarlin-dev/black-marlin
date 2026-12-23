package dev.blackmarlin.locks;

import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.testcontainers.MongoTestResource;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** MongoLocks on a MongoDB replica set in Docker. */
class MongoLocksTest extends LockStoreContract {

    private static Mongo mongo;

    @BeforeAll
    static void start() {
        Map<String, String> started = new MongoTestResource().start(Containers.config("--mongo.url=mongodb://placeholder:27017"));
        mongo = Mongo.builder().url(started.get("mongo.url")).database("locks_" + UUID.randomUUID().toString().substring(0, 8))
            .build();
    }

    @AfterAll
    static void stop() {
        mongo.close();
    }

    @Override
    LockStore store() {
        return new MongoLocks(mongo);
    }
}
