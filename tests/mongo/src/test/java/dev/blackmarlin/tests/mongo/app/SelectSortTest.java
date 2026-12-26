package dev.blackmarlin.tests.mongo.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.mongo.PageRequest;
import dev.blackmarlin.mongo.Sort;
import dev.blackmarlin.testing.MarlinTest;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The sort a select sends. An index serves only the sort it was built for: adding {@code _id}
 * to a list's sort made MongoDB read and sort every matching document to return a few. In this
 * package to reach Orders_Impl.
 */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
@MarlinTest(MongoTestModule.class)
class SelectSortTest {

    @Test
    void aListSortsByWhatItAsksAndAPageEndsWithTheIdInTheLastKeysDirection(Config config) {
        List<BsonDocument> sorts = new CopyOnWriteArrayList<>();
        MongoClientSettings settings = MongoClientSettings.builder()
            .applyConnectionString(new ConnectionString(config.getString("mongo.url", "")))
            .addCommandListener(new CommandListener() {
                @Override
                public void commandStarted(CommandStartedEvent event) {
                    if (event.getCommandName().equals("find")) {
                        // The event's document is only valid during the callback, so keep a copy.
                        sorts.add(event.getCommand().getDocument("sort", new BsonDocument()).clone());
                    }
                }
            })
            .build();
        try (Mongo mongo = Mongo.of(MongoClients.create(settings), config.getString("mongo.database", ""))) {
            Orders orders = new Orders_Impl(mongo);

            orders.select().where(Order_.status.eq(Order.State.OPEN)).orderBy(Order_.createdAt.desc()).limit(5).list();
            orders.select().orderBy(Order_.createdAt.desc()).first();
            orders.select().where(Order_.status.eq(Order.State.OPEN)).orderBy(Order_.createdAt.desc())
                .page(PageRequest.of(0, 5));
            orders.findAll(PageRequest.of(0, 5, Sort.by("createdAt")));

            assertEquals(List.of(
                BsonDocument.parse("{createdAt: -1}"),
                BsonDocument.parse("{createdAt: -1}"),
                BsonDocument.parse("{createdAt: -1, _id: -1}"),
                BsonDocument.parse("{createdAt: 1, _id: 1}")), sorts);
        }
    }
}
