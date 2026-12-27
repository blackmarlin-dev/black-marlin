package dev.blackmarlin.tests.mongo.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.errors.DatabaseException;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.mongo.MongoDataException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A repository whose MongoDB can't be reached throws MongoDataException, unavailable (ADR 0082). */
class MongoUnavailableTest {

    private Mongo mongo;
    private Orders orders;

    @BeforeEach
    void nothingListening() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        mongo = Mongo.builder().url("mongodb://127.0.0.1:" + port + "/?serverSelectionTimeoutMS=300&connectTimeoutMS=300")
            .database("shop").applyCollections(false).build();
        orders = new Orders_Impl(mongo);
    }

    @AfterEach
    void close() {
        mongo.close();
    }

    @Test
    void reads_and_writes_say_the_database_is_unavailable() {
        MongoDataException read = assertThrows(MongoDataException.class, () -> orders.findByEmail("ada@example.com"));
        assertTrue(read.unavailable(), read.getMessage());
        assertEquals("mongodb", read.store());
        assertTrue(read.getMessage().startsWith("MongoDB failed reading orders: "), read.getMessage());

        MongoDataException write = assertThrows(MongoDataException.class,
            () -> orders.insert(new Order(null, "ada@example.com", Order.State.OPEN, Instant.now(), null, List.of())));
        assertTrue(write.unavailable(), write.getMessage());
        assertTrue(DatabaseException.unavailableIn(new IllegalStateException("wrapped", write)).isPresent());
    }
}
