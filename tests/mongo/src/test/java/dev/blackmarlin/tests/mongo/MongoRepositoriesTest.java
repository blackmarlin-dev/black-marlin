package dev.blackmarlin.tests.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.MongoException;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.mongo.MongoMigrationDefinition;
import dev.blackmarlin.mongo.MongoMigrationProvider;
import dev.blackmarlin.mongo.MongoMigrationRunner;
import dev.blackmarlin.mongo.MongoTenants;
import dev.blackmarlin.mongo.Page;
import dev.blackmarlin.mongo.PageRequest;
import dev.blackmarlin.mongo.Sort;
import dev.blackmarlin.tests.mongo.app.MongoTestModule;
import dev.blackmarlin.tests.mongo.app.Customer;
import dev.blackmarlin.tests.mongo.app.Customers;
import dev.blackmarlin.tests.mongo.app.M2Order;
import dev.blackmarlin.tests.mongo.app.M2Order_;
import dev.blackmarlin.tests.mongo.app.M2Orders;
import dev.blackmarlin.tests.mongo.app.Order;
import dev.blackmarlin.tests.mongo.app.Order.State;
import dev.blackmarlin.tests.mongo.app.Orders;
import dev.blackmarlin.testing.MarlinTest;
import java.time.Instant;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIf;

/** Generated MongoDB repositories on a real replica set. */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
@MarlinTest(MongoTestModule.class)
class MongoRepositoriesTest {
    @BeforeEach
    void empty(Mongo mongo) {
        mongo.database().getCollection("orders").deleteMany(new Document());
        mongo.database().getCollection("m2_orders").deleteMany(new Document());
        mongo.database().getCollection("customers").deleteMany(new Document());
    }

    @Test
    void generatedCodecRoundTripsIdsEmbeddedRecordsListsAndEnums(Orders orders) {
        Order input = new Order(null, "ada@example.com", State.OPEN, Instant.now(),
            new Order.Address("Lagos", 10101), List.of("gift", "rush"));

        Order saved = orders.insert(input);

        assertTrue(saved.id() != null);
        assertEquals(saved, orders.getById(saved.id()));
        assertEquals(saved, orders.findByEmail("ada@example.com").orElseThrow());
        assertEquals(1, orders.count());
        assertTrue(orders.existsById(saved.id()));
    }

    @Test
    void numberedMigrationsRunBeforeListeningAndAreRecordedOnce(Mongo mongo) {
        var database = mongo.database();
        assertEquals(1, database.getCollection("migration_probe").countDocuments());
        Document history = database.getCollection(MongoMigrationRunner.HISTORY_COLLECTION).find().first();
        assertEquals(1, history.getInteger("_id"));
        assertEquals("create migration probe", history.getString("description"));
        assertTrue(history.getString("checksum").matches("[0-9a-f]{64}"));

        List<MongoMigrationDefinition> migrations = ServiceLoader.load(MongoMigrationProvider.class).stream()
            .flatMap(provider -> provider.get().migrations().stream()).toList();
        MongoMigrationRunner runner = new MongoMigrationRunner();
        assertEquals(0, runner.run(mongo, migrations));
        assertEquals(1, database.getCollection("migration_probe").countDocuments());
        // Every migration, with V1's checksum changed.
        List<MongoMigrationDefinition> edited = migrations.stream().map(m -> m.version() != 1 ? m
            : new MongoMigrationDefinition(1, "create migration probe", "changed", m.migration())).toList();
        IllegalStateException changed = assertThrows(IllegalStateException.class, () -> runner.run(mongo, edited));
        assertTrue(changed.getMessage().contains("checksum changed"), changed.getMessage());
        IllegalStateException removed = assertThrows(IllegalStateException.class, () -> runner.run(mongo, List.of()));
        assertTrue(removed.getMessage().contains("no migration classes"), removed.getMessage());
    }

    @Test
    void derivedFindersPagingAndCrudWork(Orders orders) {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<Order> inserted = orders.insertAll(List.of(
            new Order(null, "a@example.com", State.OPEN, base, null, List.of()),
            new Order(null, "b@example.com", State.OPEN, base.plusSeconds(1), null, List.of()),
            new Order(null, "c@example.com", State.OPEN, base.plusSeconds(2), null, List.of())));
        assertEquals(3, orders.findAll().size());
        assertEquals(inserted, orders.findAllById(inserted.stream().map(Order::id).toList()).stream()
            .sorted(java.util.Comparator.comparing(Order::email)).toList());

        assertEquals(List.of("b@example.com", "c@example.com"), orders.findByStatusAndCreatedAtAfter(State.OPEN, base)
            .stream().map(Order::email).sorted().toList());
        Page<Order> page = orders.findByStatus(State.OPEN,
            PageRequest.of(0, 2, Sort.by("createdAt").descending()));
        assertEquals(3, page.total());
        assertTrue(page.hasNext());
        assertEquals(List.of("c@example.com", "b@example.com"), page.items().stream().map(Order::email).toList());

        ObjectId id = page.items().getFirst().id();
        Order original = orders.getById(id);
        Order updated = orders.update(new Order(id, original.email(), State.CLOSED, original.createdAt(), null, List.of("updated")));
        assertEquals(State.CLOSED, updated.status());
        assertEquals(List.of("updated"), orders.getById(id).tags());
        assertTrue(orders.deleteById(id));
        assertFalse(orders.existsById(id));
        assertThrows(HttpStatusException.class, () -> orders.getById(id));
    }

    @Test
    void generatedValidatorAndIndexesProtectDirectDriverWrites(Mongo mongo, Orders orders) {
        List<String> indexes = mongo.database().getCollection("orders").listIndexes()
            .map(index -> index.getString("name")).into(new java.util.ArrayList<>());
        assertTrue(indexes.contains("email_uniq"), indexes.toString());
        assertTrue(indexes.contains("status_created"), indexes.toString());

        MongoException rejected = assertThrows(MongoException.class, () -> mongo.database().getCollection("orders")
            .insertOne(new Document("_id", new ObjectId()).append("email", "bad@example.com").append("status", "MISSING")));
        assertEquals(121, rejected.getCode());

        orders.insert(new Order(null, "unique@example.com", State.OPEN, Instant.now(), null, List.of()));
        HttpStatusException duplicate = assertThrows(HttpStatusException.class,
            () -> orders.insert(new Order(null, "unique@example.com", State.CLOSED, Instant.now(), null, List.of())));
        assertEquals(409, duplicate.status());
        assertTrue(duplicate.getMessage().contains("email"), duplicate.getMessage());
    }

    @Test
    void m2TypedFiltersQueriesReferencesAndAuditFieldsWork(MongoTenants tenants, Customers customers, M2Orders orders) {
        tenant(tenants, "tenant-a", () -> {
            assertThrows(IllegalArgumentException.class, () -> orders.insert(order("open", new Customer(null, "Unsaved", null))));
            Customer customer = customers.insert(new Customer(null, "Ada", null));
            M2Order inserted = orders.insert(order("open", customer));

            assertTrue(inserted.createdAt() != null);
            assertTrue(inserted.updatedAt() != null);
            assertEquals("tenant-a", inserted.tenantId());
            assertEquals(0L, inserted.version());
            assertEquals(customer, inserted.customer());
            assertEquals(List.of(inserted), orders.select().where(M2Order_.status.eq("open")).list());
            assertEquals(1, orders.select().where(M2Order_.status.eq("closed").not()).count());
            assertTrue(orders.select().where(M2Order_.status.eq("open")).skip(1).first().isEmpty());
            assertTrue(orders.select().where(M2Order_.status.eq("open")).limit(0).first().isEmpty());
            assertEquals(List.of(inserted), orders.findByQueryStatus("open"));
            assertEquals(1, orders.totalsByStatus().getFirst().getInteger("total"));
            return null;
        });
    }

    @Test
    void m2SoftDeleteRestoreAndOptimisticVersionAreScoped(MongoTenants tenants, Customers customers, M2Orders orders) {
        tenant(tenants, "tenant-a", () -> {
            Customer customer = customers.insert(new Customer(null, "Grace", null));
            M2Order inserted = orders.insert(order("open", customer));
            M2Order changed = orders.update(copy(inserted, "closed", inserted.version()));
            assertEquals(1L, changed.version());
            assertEquals(409, assertThrows(HttpStatusException.class,
                () -> orders.update(copy(inserted, "stale", inserted.version()))).status());

            assertTrue(orders.deleteById(changed.id()));
            assertTrue(orders.findById(changed.id()).isEmpty());
            assertEquals(1, orders.select().withDeleted().count());
            assertTrue(orders.restoreById(changed.id()));
            assertEquals("closed", orders.getById(changed.id()).status());
            assertTrue(orders.deleteById(changed.id()));
            assertTrue(orders.purgeById(changed.id()));
            return null;
        });
    }

    @Test
    void anUpdateKeepsTheStoredCreationFieldsAndStoresDollarTextAsText(MongoTenants tenants, Customers customers,
                                                                        M2Orders orders) {
        tenant(tenants, "tenant-a", () -> {
            Customer customer = customers.insert(new Customer(null, "Ada", null));
            M2Order inserted = orders.insert(order("open", customer));
            M2Order forged = new M2Order(inserted.id(), "$status", customer, java.time.Instant.EPOCH, null, "mallory", null,
                null, "tenant-b", inserted.version());

            M2Order changed = orders.update(forged);

            assertEquals("$status", changed.status(), "text that looks like a field path is stored as written");
            assertEquals(inserted.createdAt(), changed.createdAt());
            assertEquals(inserted.createdBy(), changed.createdBy());
            assertEquals("tenant-a", changed.tenantId());
            assertEquals(changed, orders.getById(inserted.id()));
            return null;
        });
    }

    @Test
    void m2TenantIsolationWorksAcrossExplicitScopes(MongoTenants tenants, Customers customers, M2Orders orders) {
        Customer customerB = tenant(tenants, "tenant-b", () -> customers.insert(new Customer(null, "B", null)));
        tenant(tenants, "tenant-a", () -> {
            Customer customerA = customers.insert(new Customer(null, "A", null));
            orders.insert(order("open", customerA));
            assertEquals(400, assertThrows(HttpStatusException.class, () -> orders.insert(order("invalid-ref", customerB))).status());
            return null;
        });
        tenant(tenants, "tenant-b", () -> {
            orders.insert(order("open", customerB));
            return null;
        });
        assertEquals(1, tenant(tenants, "tenant-a", orders::count));
        assertEquals(1, tenant(tenants, "tenant-b", orders::count));
        try {
            assertEquals(2, tenants.acrossTenants("test cross-tenant reporting", orders::count));
            assertEquals(2, tenants.acrossTenants("test cross-tenant aggregation", () ->
                orders.totalsByStatus().getFirst().getInteger("total")));
            assertThrows(IllegalStateException.class, () -> tenants.acrossTenants("verify reads stay read-only", () ->
                orders.insert(order("blocked", null))));
        } catch (Exception error) {
            throw new AssertionError(error);
        }

    }

    @Test
    void m2TransactionsCommitAndRollbackOnReplicaSets(Mongo mongo, MongoTenants tenants, Customers customers, M2Orders orders) {
        boolean transactionsAvailable;
        try {
            mongo.verifyAvailable();
            transactionsAvailable = true;
        } catch (IllegalStateException standalone) {
            transactionsAvailable = false;
        }
        Assumptions.assumeTrue(transactionsAvailable, "MongoDB transactions need a replica set.");

        AtomicBoolean afterCommit = new AtomicBoolean();
        tenant(tenants, "tenant-c", () -> {
            assertThrows(IllegalArgumentException.class, () -> mongo.inTransaction(() -> {
                orders.insert(order("rolled-back", customers.insert(new Customer(null, "Rollback", null))));
                throw new IllegalArgumentException("rollback");
            }));
            assertEquals(0, orders.count());
            mongo.inTransaction(() -> {
                orders.insert(order("committed", customers.insert(new Customer(null, "Commit", null))));
                mongo.afterCommit(() -> afterCommit.set(true));
                return null;
            });
            assertTrue(afterCommit.get());
            assertEquals(1, orders.count());
            return null;
        });
    }

    @Test
    void aDocumentWithNothingRequiredGetsAValidatorMongoDbAccepts(dev.blackmarlin.tests.mongo.app.Notes notes, Mongo mongo) {
        mongo.database().getCollection("notes").drop();
        // The collection is created with its validator on first use; an empty "required" list would fail here.
        var saved = notes.insert(new dev.blackmarlin.tests.mongo.app.Note(null, null));
        assertEquals(saved, notes.getById(saved.id()));
    }

    @Test
    void aNullListIsStoredAsNull(Orders orders) {
        Order saved = orders.insert(new Order(null, "no-tags@example.com", State.OPEN, Instant.now(), null, null));
        assertNull(orders.getById(saved.id()).tags());
    }

    @Test
    void aDuplicateInInsertAllAnswers409NamingTheField(Orders orders) {
        HttpStatusException duplicate = assertThrows(HttpStatusException.class, () -> orders.insertAll(List.of(
            new Order(null, "twice@example.com", State.OPEN, Instant.now(), null, List.of()),
            new Order(null, "twice@example.com", State.OPEN, Instant.now(), null, List.of()))));
        assertEquals(409, duplicate.status());
        assertTrue(duplicate.getMessage().contains("email"), duplicate.getMessage());
    }

    @Test
    void mongoTenantsKeysCachesAndEventsByTenant(MongoTenants tenants) throws Exception {
        assertEquals("tenant:tenant-a", tenants.runAs("tenant-a", tenants::dataScope));
        assertEquals("across-tenants", tenants.acrossTenants("test", tenants::dataScope));
        assertEquals("tenant-b", tenants.runIn("tenant:tenant-b", tenants::current));
    }

    @Test
    void indexesAreBuiltAfterMigrationsCanFixTheData(Mongo mongo) {
        String name = "review_unique_" + new ObjectId().toHexString();
        var collection = mongo.database().getCollection(name);
        collection.insertMany(List.of(new Document("email", "same@example.com"), new Document("email", "same@example.com")));
        mongo.prepare(name, new Document("bsonType", "object"), List.of(new dev.blackmarlin.mongo.IndexSpec(
            new Document("email", 1), "email_uniq", true, "", null)));

        // Declaring sends nothing; building the index on duplicates fails naming the fix.
        IllegalStateException refused = assertThrows(IllegalStateException.class, mongo::applyCollections);
        assertTrue(refused.getMessage().contains("Remove the duplicates in a numbered @Migration"), refused.getMessage());

        // What a migration would do, then the index builds.
        collection.deleteOne(new Document("email", "same@example.com"));
        mongo.applyCollections();
        List<String> indexes = collection.listIndexes().map(index -> index.getString("name")).into(new java.util.ArrayList<>());
        assertTrue(indexes.contains("email_uniq"), indexes.toString());
        collection.drop();
    }

    @Test
    void withCollectionsApplyOffNothingIsCreated(dev.blackmarlin.core.config.Config config) {
        String name = "unmanaged_" + new ObjectId().toHexString();
        try (Mongo unmanaged = Mongo.builder().fromConfig(config).applyCollections(false).build()) {
            unmanaged.prepare(name, new Document("bsonType", "object").append("required", List.of("email")),
                List.of(new dev.blackmarlin.mongo.IndexSpec(new Document("email", 1), "email_uniq", true, "", null)));
            unmanaged.applyCollections();
            List<String> collections = unmanaged.database().listCollectionNames().into(new java.util.ArrayList<>());
            assertFalse(collections.contains(name), "no collection, validator or index: " + collections);
        }
    }

    @Test
    void transactionsAskTheServerOnceWhetherItIsAReplicaSet(dev.blackmarlin.core.config.Config config) {
        java.util.concurrent.atomic.AtomicInteger hellos = new java.util.concurrent.atomic.AtomicInteger();
        var settings = com.mongodb.MongoClientSettings.builder()
            .applyConnectionString(new com.mongodb.ConnectionString(config.getString("mongo.url", "")))
            .addCommandListener(new com.mongodb.event.CommandListener() {
                @Override
                public void commandStarted(com.mongodb.event.CommandStartedEvent event) {
                    if (event.getCommandName().equals("hello")) hellos.incrementAndGet();
                }
            })
            .build();
        try (Mongo counted = Mongo.of(com.mongodb.client.MongoClients.create(settings), config.getString("mongo.database", ""))) {
            counted.verifyAvailable();
            counted.inTransaction(() -> null);
            counted.inTransaction(() -> null);
            assertEquals(1, hellos.get());
        }
    }

    private static M2Order order(String status, Customer customer) {
        return new M2Order(null, status, customer, null, null, null, null, null, null, 0);
    }

    private static M2Order copy(M2Order value, String status, long version) {
        return new M2Order(value.id(), status, value.customer(), value.createdAt(), value.updatedAt(),
            value.createdBy(), value.updatedBy(), value.deletedAt(), value.tenantId(), version);
    }

    private static <T> T tenant(MongoTenants tenants, String tenant, java.util.concurrent.Callable<T> work) {
        try {
            return tenants.runAs(tenant, work);
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }
}
