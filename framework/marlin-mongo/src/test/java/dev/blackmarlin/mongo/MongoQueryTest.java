package dev.blackmarlin.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Test;

class MongoQueryTest {

    @Test
    void bindsValuesWithoutParsingThemAsMongoSyntax() {
        String hostile = "x\"}, $where: 'return true' // ?1";

        Document filter = MongoQuery.filter("{ name: ?0, nested: { value: ?1 } }", hostile, 42);

        assertEquals(hostile, filter.getString("name"));
        assertEquals(42, ((Document) filter.get("nested")).getInteger("value"));
    }

    @Test
    void bindsAcrossPipelineStagesAndRejectsMissingArguments() {
        List<Document> pipeline = MongoQuery.pipeline(
            List.of("{$match: { status: ?0 }}", "{$limit: ?1}"), "open", 5);

        assertEquals("open", ((Document) pipeline.getFirst().get("$match")).getString("status"));
        assertEquals(5, pipeline.getLast().getInteger("$limit"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> MongoQuery.filter("{ status: ?1 }", "open"));
        assertEquals(true, error.getMessage().contains("has no method argument"));
    }
}
