package dev.blackmarlin.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoSocketOpenException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import dev.blackmarlin.core.errors.DatabaseException;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;

/** Which MongoDB errors mean "try again shortly" (ADR 0082). */
class MongoDataExceptionTest {

    private static MongoDataException command(int code) {
        BsonDocument reply = new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(code))
            .append("errmsg", new BsonString("error " + code));
        return MongoDataException.of("reading orders", new MongoCommandException(reply, new ServerAddress()));
    }

    @Test
    void no_server_in_time_a_failed_socket_or_a_node_stepping_down_is_unavailable() {
        assertTrue(MongoDataException.of("reading orders",
            new MongoTimeoutException("Timed out while waiting for a server")).unavailable());
        assertTrue(MongoDataException.of("reading orders",
            new MongoSocketOpenException("refused", new ServerAddress())).unavailable());
        for (int code : new int[] {91, 189, 10107, 11600, 11602, 13435, 13436}) {
            assertTrue(command(code).unavailable(), "code " + code);
        }
    }

    @Test
    void a_rejected_document_or_a_bad_query_is_not() {
        for (int code : new int[] {121, 2, 50, 13}) {
            assertFalse(command(code).unavailable(), "code " + code);
        }
        MongoDataException invalid = command(121);
        assertEquals(121, invalid.code());
        assertEquals("mongodb", invalid.store());
        assertTrue(invalid.getMessage().startsWith("MongoDB failed reading orders: "), invalid.getMessage());
        assertTrue(invalid instanceof DatabaseException);
    }
}
