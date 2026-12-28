package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MongoRepositoriesTest {
    private static final String IMPORTS = """
        package shop;
        import dev.blackmarlin.mongo.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.annotations.Provides;
        import dev.blackmarlin.core.config.Config;
        import java.time.Instant;
        import java.util.List;
        import java.util.Optional;
        import org.bson.types.ObjectId;
        """;

    private static Map<String, String> sources(String repositoryDeclaration) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", """
            package shop;
            import dev.blackmarlin.mongo.Document;
            import dev.blackmarlin.mongo.Id;
            import dev.blackmarlin.mongo.Index;
            import dev.blackmarlin.mongo.Unique;
            import dev.blackmarlin.validation.NotBlank;
            import dev.blackmarlin.validation.Size;
            import java.time.Instant;
            import java.util.List;
            import org.bson.types.ObjectId;
            @Document("orders")
            @Index(value = {"status", "createdAt desc", "id desc"}, name = "status_created")
            public record Order(@Id ObjectId id, @Unique @NotBlank String email, State status,
                                Instant createdAt, Address shipping, @Size(max = 3) List<String> tags) {}
            """);
        sources.put("shop.State", "package shop; public enum State { OPEN, CLOSED }");
        sources.put("shop.Address", "package shop; public record Address(String city, int zip) {}");
        sources.put("shop.OrdersRepository", IMPORTS + repositoryDeclaration);
        sources.put("shop.OrdersModule", IMPORTS + """
            @Module(providers = OrdersRepository.class)
            public final class OrdersModule {
                @Provides static Mongo mongo(Config config) {
                    return Mongo.builder().fromConfig(config).build();
                }
            }
            """);
        return sources;
    }

    @Test
    void generatesReadableCodecRepositoryValidatorIndexesAndWiring() {
        var compilation = Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                Optional<Order> findByEmail(String email);
                Page<Order> findByStatusAndCreatedAtAfter(State status, Instant createdAt, PageRequest page);
            }
            """));
        compilation.assertSucceeded();

        String codec = compilation.generatedSource("shop.Order_Codec");
        assertTrue(codec.contains("document.put(\"_id\", dev.blackmarlin.mongo.Values.write(value.id()))"), codec);
        assertTrue(codec.contains("shop.Address_Codec.INSTANCE.toDocument(value.shipping())"), codec);
        assertTrue(codec.contains("Values.mapValue(value.tags()"), codec);
        assertTrue(codec.contains("Values.enumValue(document.get(\"status\"), shop.State::valueOf)"), codec);
        assertTrue(codec.contains("public static Document schema()"), codec);
        assertTrue(codec.contains("\\\"_id\\\":{\\\"bsonType\\\":\\\"objectId\\\"}"), codec);
        assertTrue(codec.contains("\\\"email\\\":{\\\"bsonType\\\":\\\"string\\\",\\\"minLength\\\":1}"), codec);
        assertTrue(codec.contains("\\\"maxItems\\\":3"), codec);
        // A list that isn't required can be null, as the record allows.
        assertTrue(codec.contains("\\\"tags\\\":{\\\"bsonType\\\":[\\\"array\\\",\\\"null\\\"]"), codec);
        assertTrue(codec.contains("\\\"status\\\":{\\\"bsonType\\\":[\\\"string\\\",\\\"null\\\"],\\\"enum\\\":[\\\"OPEN\\\",\\\"CLOSED\\\",null]}"), codec);
        assertTrue(codec.contains("new IndexSpec(") && codec.contains("status_created"), codec);

        String repository = compilation.generatedSource("shop.OrdersRepository_Impl");
        assertTrue(repository.contains("Filters.eq(\"email\", Values.write(email))"), repository);
        assertTrue(repository.contains("Filters.gt(\"createdAt\", Values.write(createdAt))"), repository);
        assertTrue(repository.contains("page(Filters.and("), repository);
        assertTrue(repository.contains("new org.bson.types.ObjectId()"), repository);

        String wiring = compilation.generatedSource("shop.OrdersModule_Wiring");
        assertTrue(wiring.contains("new shop.OrdersRepository_Impl(mongo)"), wiring);
        assertFalse(wiring.contains("new OrdersRepository("), wiring);
        String validator = compilation.generatedSource("shop.Order_Validator");
        assertTrue(validator.contains("Check.notBlank"), validator);
    }

    @Test
    void aModuleInAnotherPackageCreatesTheRepository() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.entity.Order", """
            package shop.entity;
            import dev.blackmarlin.mongo.Document;
            import dev.blackmarlin.mongo.Id;
            import java.util.UUID;
            @Document("orders")
            public record Order(@Id UUID id, String email) {}
            """);
        sources.put("shop.repository.OrdersRepository", """
            package shop.repository;
            import dev.blackmarlin.mongo.CrudRepository;
            import dev.blackmarlin.mongo.Repository;
            import java.util.UUID;
            import shop.entity.Order;
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, UUID> {}
            """);
        sources.put("shop.AppModule", IMPORTS + """
            import shop.repository.OrdersRepository;
            @Module(providers = OrdersRepository.class)
            public final class AppModule {
                @Provides static Mongo mongo(Config config) {
                    return Mongo.builder().fromConfig(config).build();
                }
            }
            """);
        var compilation = Compilation.compile(sources);
        compilation.assertSucceeded();
        String repository = compilation.generatedSource("shop.repository.OrdersRepository_Impl");
        assertTrue(repository.contains("public final class OrdersRepository_Impl"), repository);
    }

    @Test
    void theDevUiCatalogDescribesDocumentsIndexesAndWhatEachMethodSends() {
        var compilation = Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                Optional<Order> findByEmail(String email);
                Page<Order> findByStatusAndCreatedAtAfter(State status, Instant createdAt, PageRequest page);
                @Query("{ status: ?0 }") List<Order> byStatus(String status);
                @Aggregate({"{$match: {status: ?0}}", "{$sort: {createdAt: -1}}"}) List<Order> sorted(String status);
            }
            """));
        compilation.assertSucceeded();
        Map<?, ?> catalog = (Map<?, ?>) new SchemaCheck.JsonReader(compilation.resource(MongoCatalog.FILE)).read();

        Map<?, ?> order = (Map<?, ?>) ((List<?>) catalog.get("documents")).getFirst();
        assertEquals("orders", order.get("collection"));
        assertEquals("shop.Order", order.get("type"));
        Map<?, ?> id = (Map<?, ?>) ((List<?>) order.get("fields")).getFirst();
        assertEquals("_id", id.get("field"));
        assertEquals(List.of("id"), id.get("markers"));
        assertEquals("ObjectId", id.get("javaType"));
        List<?> indexes = (List<?>) order.get("indexes");
        Map<?, ?> compound = indexes.stream().map(x -> (Map<?, ?>) x)
            .filter(x -> "status_created".equals(x.get("name"))).findFirst().orElseThrow();
        assertEquals("{\"status\": 1, \"createdAt\": -1, \"_id\": -1}", compound.get("keys"));
        assertEquals(false, compound.get("unique"));
        assertTrue(indexes.toString().contains("email_uniq"), indexes.toString());
        assertTrue(((String) order.get("schema")).contains("\"bsonType\""), order.toString());

        Map<?, ?> repository = (Map<?, ?>) ((List<?>) catalog.get("repositories")).getFirst();
        assertEquals("Order", repository.get("document"));
        assertTrue(((List<?>) repository.get("builtIn")).contains("findById"), repository.toString());
        Map<String, Map<?, ?>> methods = new LinkedHashMap<>();
        for (Object m : (List<?>) repository.get("methods")) methods.put((String) ((Map<?, ?>) m).get("name"), (Map<?, ?>) m);
        assertEquals("derived", methods.get("findByEmail").get("kind"));
        assertEquals("{\"email\": ?0}", methods.get("findByEmail").get("filter"));
        assertEquals("Optional<Order> findByEmail(String email)", methods.get("findByEmail").get("signature"));
        assertEquals("{\"status\": ?0, \"createdAt\": {\"$gt\": ?1}}", methods.get("findByStatusAndCreatedAtAfter").get("filter"));
        assertEquals("query", methods.get("byStatus").get("kind"));
        assertEquals("{ status: ?0 }", methods.get("byStatus").get("filter"));
        assertEquals("aggregate", methods.get("sorted").get("kind"));
        assertEquals(List.of("{$match: {status: ?0}}", "{$sort: {createdAt: -1}}"), methods.get("sorted").get("pipeline"));
    }

    @Test
    void anUnknownFinderComponentFailsTheBuild() {
        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                List<Order> findByEmai(String email);
            }
            """)).assertError("findByEmai refers to 'emai', which isn't a component of Order (did you mean email?).",
                "Components: id, email");
        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                List<Order> findByEmailAndStatsIn(String email, List<String> statuses);
            }
            """)).assertError("findByEmailAndStatsIn refers to 'stats', which isn't a component of Order (did you mean status?).");
    }

    @Test
    void aMongoRepositoryMustNameItsDocumentAndId() {
        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, String> {
                List<Order> findByEmail(String email);
            }
            """)).assertError("declares ObjectId", "Use the document's @Id type");
    }

    @Test
    void aDocumentNeedsOneSupportedId() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") public record Bad(String name) {}");
        Compilation.compile(source).assertError("needs exactly one @dev.blackmarlin.mongo.Id component");
    }

    @Test
    void anIdCannotBeRemappedAwayFromMongoIdsRequiredField() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") public record Bad("
            + "@dev.blackmarlin.mongo.Id @dev.blackmarlin.mongo.Field(\"key\") String id) {}");
        Compilation.compile(source).assertError("is always stored as MongoDB's _id", "Remove @Field from the id component");
    }

    @Test
    void ttlIndexesNeedADateComponent() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") "
            + "@dev.blackmarlin.mongo.Index(value = \"name\", expireAfter = \"30d\") "
            + "public record Bad(@dev.blackmarlin.mongo.Id String id, String name) {}");
        Compilation.compile(source).assertError("needs an Instant or Date component", "Use a date field");
    }

    @Test
    void invalidDocumentAndEmbeddedFieldsNameTheirFixes() {
        Compilation.compile(Map.of("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad/name\") "
            + "public record Bad(@dev.blackmarlin.mongo.Id String id) {}"))
            .assertError("needs a nonempty collection name", "Change the collection name");

        Map<String, String> embedded = new LinkedHashMap<>();
        embedded.put("shop.Root", "package shop; @dev.blackmarlin.mongo.Document(\"root\") public record Root("
            + "@dev.blackmarlin.mongo.Id String id, Address address) {}");
        embedded.put("shop.Address", "package shop; public record Address("
            + "@dev.blackmarlin.mongo.Field(\"bad.name\") String city) {}");
        Compilation.compile(embedded).assertError("@Field on embedded component Address.city", "Change the field name");

        Map<String, String> duplicate = new LinkedHashMap<>();
        duplicate.put("shop.Root", "package shop; @dev.blackmarlin.mongo.Document(\"root\") public record Root("
            + "@dev.blackmarlin.mongo.Id String id, Address address) {}");
        duplicate.put("shop.Address", "package shop; public record Address("
            + "@dev.blackmarlin.mongo.Field(\"same\") String city, @dev.blackmarlin.mongo.Field(\"same\") String zip) {}");
        Compilation.compile(duplicate).assertError("stores two components as same", "Give them different @Field names");

        Map<String, String> embeddedId = new LinkedHashMap<>();
        embeddedId.put("shop.Root", "package shop; @dev.blackmarlin.mongo.Document(\"root\") public record Root("
            + "@dev.blackmarlin.mongo.Id String id, Address address) {}");
        embeddedId.put("shop.Address", "package shop; public record Address(@dev.blackmarlin.mongo.Id String id) {}");
        Compilation.compile(embeddedId).assertError("Embedded MongoDB records cannot declare @Id", "Put @Id on the @Document record");
    }

    @Test
    void repositoryAndIndexDeclarationsAreCheckedAtBuildTime() {
        Compilation.compile(Map.of("shop.Bad", "package shop; @dev.blackmarlin.mongo.Repository public class Bad {}"))
            .assertError("@Repository goes on a non-generic interface", "Make Bad an interface");

        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository {
                List<Order> findByEmail(String email);
            }
            """)).assertError("doesn't extend dev.blackmarlin.mongo.CrudRepository<Document, Id>");

        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                String findByEmail(String email);
            }
            """)).assertError("must return Optional<Order>, List<Order> or Page<Order>");

        Compilation.compile(sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                Optional<Order> findByEmail(Integer email);
            }
            """)).assertError("parameter email must have type String for email");

        Map<String, String> unknownIndex = new LinkedHashMap<>();
        unknownIndex.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") "
            + "@dev.blackmarlin.mongo.Index(\"missing\") public record Bad(@dev.blackmarlin.mongo.Id String id) {}");
        Compilation.compile(unknownIndex).assertError("names unknown component missing", "Use one of [id]");

        Map<String, String> badExpiry = new LinkedHashMap<>();
        badExpiry.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") "
            + "@dev.blackmarlin.mongo.Index(value = \"expiresAt\", expireAfter = \"-1d\") "
            + "public record Bad(@dev.blackmarlin.mongo.Id String id, java.time.Instant expiresAt) {}");
        Compilation.compile(badExpiry).assertError("needs a positive whole-second duration");

        Map<String, String> badPartial = new LinkedHashMap<>();
        badPartial.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") "
            + "@dev.blackmarlin.mongo.Index(value = \"status\", where = \"status = OPEN\") "
            + "public record Bad(@dev.blackmarlin.mongo.Id String id, String status) {}");
        Compilation.compile(badPartial).assertError("must be a MongoDB partial-filter JSON object");
    }

    @Test
    void m2GeneratesTypedFiltersReferencesSystemFieldsAndCheckedQueries() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Customer", "package shop; @dev.blackmarlin.mongo.Document(\"customers\") "
            + "public record Customer(@dev.blackmarlin.mongo.Id org.bson.types.ObjectId id, String name) {}");
        sources.put("shop.Order", "package shop; import java.time.Instant; import dev.blackmarlin.mongo.*; "
            + "@Document(\"orders\") public record Order(@Id org.bson.types.ObjectId id, @Ref(Customer.class) Customer customer, "
            + "String status, @CreatedAt Instant createdAt, @UpdatedAt Instant updatedAt, @CreatedBy String createdBy, "
            + "@UpdatedBy String updatedBy, @DeletedAt Instant deletedAt, @TenantId String tenantId, @Version long version) {}");
        sources.put("shop.Orders", IMPORTS + """
            @Repository
            public interface Orders extends SoftDeleteRepository<Order, ObjectId> {
                @Query("{ status: ?0 }") List<Order> byStatus(String status);
                @Aggregate({"{$match: {status: ?0}}", "{$sort: {createdAt: -1}}"}) List<Order> groupedByStatus(String status);
            }
            """);
        sources.put("shop.MongoModule", IMPORTS + """
            @Module(providers = Orders.class)
            public final class MongoModule {
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
                @Provides static MongoTenants mongoTenants() { return MongoTenants.fromClaim("tenant"); }
            }
            """);

        var compilation = Compilation.compile(sources);
        compilation.assertSucceeded();

        String codec = compilation.generatedSource("shop.Order_Codec");
        assertTrue(codec.contains("new dev.blackmarlin.mongo.ReferenceSpec(\"customer\", \"customer\", \"customers\""), codec);
        assertTrue(codec.contains("get(\"_id\")"), codec);
        assertTrue(codec.contains("references.get(\"customer\")"), codec);
        assertTrue(codec.contains("\"tenantId\""), codec);

        String metamodel = compilation.generatedSource("shop.Order_");
        assertTrue(metamodel.contains("MongoProperty<shop.Order, java.lang.String> status"), metamodel);
        assertTrue(metamodel.contains("MongoProperty<shop.Order, java.lang.Long> version"), metamodel);

        String repository = compilation.generatedSource("shop.Orders_Impl");
        assertTrue(repository.contains("super(mongo, shop.Order_Codec.INSTANCE"), repository);
        assertTrue(repository.contains("List.of(new DocumentField(\"id\", \"_id\", DocumentField.Kind.ID"), repository);
        assertTrue(repository.contains("new DocumentField(\"version\", \"version\", DocumentField.Kind.VERSION"), repository);
        assertTrue(repository.contains("query(\"{ status: ?0 }\", status)"), repository);
        assertTrue(repository.contains("aggregateEntities(List.of("), repository);
        assertTrue(repository.contains("restoreById(org.bson.types.ObjectId id)"), repository);
        assertTrue(repository.contains("purgeById(org.bson.types.ObjectId id)"), repository);

        String wiring = compilation.generatedSource("shop.MongoModule_Wiring");
        assertTrue(wiring.contains("new shop.Orders_Impl(mongo, mongoTenants)"), wiring);
    }

    @Test
    void mongoCanBackTheExistingTransactionalProvider() {
        Map<String, String> sources = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {}
            """);
        sources.put("shop.Payments", "package shop; public class Payments { public Payments() {} "
            + "@dev.blackmarlin.annotations.Transactional public void save() {} }");
        sources.put("shop.OrdersModule", IMPORTS + """
            @Module(providers = {OrdersRepository.class, Payments.class})
            public final class OrdersModule {
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
            }
            """);

        Compilation compilation = Compilation.compile(sources);
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("shop.Payments_Transactional").contains("this.transactions.verifyAvailable();"),
            compilation.generatedSource("shop.Payments_Transactional"));
        assertTrue(compilation.generatedSource("shop.OrdersModule_Wiring")
            .contains("c.resolve(dev.blackmarlin.core.tx.Transactions.class, mongo)"),
            compilation.generatedSource("shop.OrdersModule_Wiring"));
    }

    @Test
    void tenantScopedReferenceNeedsMongoTenants() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Customer", "package shop; @dev.blackmarlin.mongo.Document(\"customers\") public record Customer("
            + "@dev.blackmarlin.mongo.Id org.bson.types.ObjectId id, @dev.blackmarlin.mongo.TenantId String tenantId) {}");
        sources.put("shop.Order", "package shop; @dev.blackmarlin.mongo.Document(\"orders\") public record Order("
            + "@dev.blackmarlin.mongo.Id org.bson.types.ObjectId id, @dev.blackmarlin.mongo.Ref(Customer.class) Customer customer) {}");
        sources.put("shop.Orders", IMPORTS + "@Repository public interface Orders extends CrudRepository<Order, ObjectId> {}");
        sources.put("shop.MongoModule", IMPORTS + "@Module(providers = Orders.class) public final class MongoModule { "
            + "@Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); } }");

        Compilation.compile(sources).assertError("reads a MongoDB @TenantId document, so it needs MongoTenants");
    }

    @Test
    void checkedMongoQueriesRejectUnknownFieldsAndBadPlaceholders() {
        Map<String, String> unknown = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Query("{ missing: ?0 }") List<Order> find(String value);
            }
            """);
        Compilation.compile(unknown).assertError("MongoDB query names unknown Order field missing");

        Map<String, String> missingParameter = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Query("{ email: ?1 }") List<Order> find(String value);
            }
            """);
        Compilation.compile(missingParameter).assertError("placeholder ?1 has no method argument");

        Map<String, String> badAggregate = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Aggregate({"{$sort: {missing: 1}}"}) List<org.bson.Document> byMissingField();
            }
            """);
        Compilation.compile(badAggregate).assertError("names unknown Order field missing");

        Map<String, String> unusedArgument = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Query("{ status: ?0 }") List<Order> find(String used, String unused);
            }
            """);
        Compilation.compile(unusedArgument).assertError("doesn't use method argument 1");

        Map<String, String> nestedFieldPath = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Query("{ \\\"shipping.zip\\\": ?0 }") List<Order> findByPostalCode(int postalCode);
            }
            """);
        Compilation.compile(nestedFieldPath).assertSucceeded();

        Map<String, String> unknownNestedField = sources("""
            @Repository
            public interface OrdersRepository extends CrudRepository<Order, ObjectId> {
                @Query("{ \\\"shipping.missing\\\": ?0 }") List<Order> findByPostalCode(int postalCode);
            }
            """);
        Compilation.compile(unknownNestedField).assertError("names unknown Address field missing");
    }

    @Test
    void referencesAndSystemFieldsNameInvalidTypes() {
        Map<String, String> invalid = new LinkedHashMap<>();
        invalid.put("shop.Customer", "package shop; @dev.blackmarlin.mongo.Document(\"customers\") "
            + "public record Customer(@dev.blackmarlin.mongo.Id String id) {}");
        invalid.put("shop.Order", "package shop; @dev.blackmarlin.mongo.Document(\"orders\") public record Order("
            + "@dev.blackmarlin.mongo.Id String id, @dev.blackmarlin.mongo.Ref(Customer.class) String customer, "
            + "@dev.blackmarlin.mongo.Version String version) {}");
        Compilation compilation = Compilation.compile(invalid);
        assertTrue(compilation.errors().stream().anyMatch(error -> error.contains("@Ref on Order.customer must name the same @Document record")),
            compilation.errors().toString());
        assertTrue(compilation.errors().stream().anyMatch(error -> error.contains("@Version needs an int or long component")),
            compilation.errors().toString());

        Map<String, String> duplicateVersion = new LinkedHashMap<>();
        duplicateVersion.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") public record Bad("
            + "@dev.blackmarlin.mongo.Id String id, @dev.blackmarlin.mongo.Version long first, "
            + "@dev.blackmarlin.mongo.Version long second) {}");
        Compilation.compile(duplicateVersion).assertError("has more than one @Version component");
    }

    private static Map<String, String> postgresAndMongo(String paymentsClass) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Payments", "package shop; import dev.blackmarlin.annotations.Transactional;"
            + " import dev.blackmarlin.data.Db; import dev.blackmarlin.mongo.Mongo; " + paymentsClass);
        sources.put("shop.AppModule", """
            package shop;
            import dev.blackmarlin.annotations.Module;
            import dev.blackmarlin.annotations.Provides;
            import dev.blackmarlin.core.config.Config;
            import dev.blackmarlin.data.Db;
            import dev.blackmarlin.mongo.Mongo;
            @Module(providers = Payments.class)
            public final class AppModule {
                @Provides static Db db(Config config) { return Db.builder().fromConfig(config, "db").build(); }
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
            }
            """);
        return sources;
    }

    @Test
    void withPostgresAndMongoATransactionalClassMustNameItsStore() {
        Compilation compilation = Compilation.compile(postgresAndMongo(
            "public class Payments { public Payments() {} @Transactional public void save() {} }"));
        compilation.assertError("Payments uses @Transactional and can see Db and Mongo",
            "@Transactional(Db.class) or @Transactional(Mongo.class)");
        // One error, not a second one saying there's no provider at all.
        assertFalse(compilation.errors().stream().anyMatch(e -> e.contains("doesn't provide one")), compilation.errors().toString());
    }

    @Test
    void transactionalNamesTheStoreItRunsOn() {
        Compilation compilation = Compilation.compile(postgresAndMongo(
            "@Transactional(Mongo.class) public class Payments { public Payments() {} public void save() {} }"));
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("new shop.Payments_Transactional(mongo)"), wiring);
    }

    @Test
    void aClassRunsItsTransactionsOnOneStore() {
        Compilation.compile(postgresAndMongo("public class Payments { public Payments() {}"
                + " @Transactional(Db.class) public void charge() {} @Transactional(Mongo.class) public void record() {} }"))
            .assertError("Payments names Db and Mongo in @Transactional", "Move the methods for each store into a class of their own");
    }

    @Test
    void transactionalMustNameATransactionsProvider() {
        Compilation.compile(postgresAndMongo(
                "public class Payments { public Payments() {} @Transactional(String.class) public void save() {} }"))
            .assertError("@Transactional(String.class) names a class that doesn't run transactions", "such as Db or Mongo");
    }

    @Test
    void columnIsForTablesNotDocuments() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("shop.Bad", "package shop; @dev.blackmarlin.mongo.Document(\"bad\") public record Bad("
            + "@dev.blackmarlin.mongo.Id String id, @dev.blackmarlin.data.Column(\"full_name\") String name) {}");
        Compilation.compile(source).assertError("@Column on Bad.name is for table columns, and MongoDB documents have fields.",
            "@Field(\"...\") from dev.blackmarlin.mongo");
    }

    // ------------------------------------------------------------------ Money and Currency (ADR 0083, phase 3)

    private static Map<String, String> wallets(String finders) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Wallet", """
            package shop;
            import dev.blackmarlin.money.Currency;
            import dev.blackmarlin.money.InCurrency;
            import dev.blackmarlin.money.Money;
            import dev.blackmarlin.mongo.Document;
            import dev.blackmarlin.mongo.Id;
            import org.bson.types.ObjectId;
            @Document("wallets")
            public record Wallet(@Id ObjectId id, @InCurrency("NGN") Money limit, Money balance, Currency home) {}
            """);
        sources.put("shop.Wallets", IMPORTS + """
            import dev.blackmarlin.money.Currency;
            import dev.blackmarlin.money.Money;
            @Repository
            public interface Wallets extends CrudRepository<Wallet, ObjectId> {
            """ + finders + "\n}");
        sources.put("shop.WalletsModule", IMPORTS + """
            @Module(providers = Wallets.class)
            public final class WalletsModule {
                @Provides static Mongo mongo(Config config) {
                    return Mongo.builder().fromConfig(config).build();
                }
            }
            """);
        return sources;
    }

    @Test
    void moneyIsADecimalInItsCurrencyOrAnAmountAndACurrency() {
        var compilation = Compilation.compile(wallets("""
                List<Wallet> findByLimitGreaterThan(Money limit);
                List<Wallet> findByBalance(Money balance);
                List<Wallet> findByHomeIn(List<Currency> homes);
            """));
        compilation.assertSucceeded();
        String codec = compilation.generatedSource("shop.Wallet_Codec");
        assertTrue(codec.contains("dev.blackmarlin.mongo.Values.write(dev.blackmarlin.money.MoneyColumns.amount(value.limit(),"
            + " \"NGN\"))"), codec);
        assertTrue(codec.contains("new org.bson.Document(\"amount\", dev.blackmarlin.mongo.Values.write(value.balance().amount()))"
            + ".append(\"currency\", value.balance().currency().code())"), codec);
        assertTrue(codec.contains("dev.blackmarlin.money.MoneyColumns.code(value.home())"), codec);
        assertTrue(codec.contains("dev.blackmarlin.money.MoneyColumns.money(dev.blackmarlin.mongo.Values.decimal("
            + "document.get(\"limit\")), \"NGN\")"), codec);
        assertTrue(codec.contains("dev.blackmarlin.money.MoneyColumns.currency((String) document.get(\"home\"))"), codec);
        assertTrue(codec.contains("\\\"required\\\":[\\\"amount\\\",\\\"currency\\\"]"), codec);
        assertTrue(codec.contains("\\\"limit\\\":{\\\"bsonType\\\":[\\\"decimal\\\",\\\"null\\\"]}"), codec);
        String repository = compilation.generatedSource("shop.Wallets_Impl");
        assertTrue(repository.contains("dev.blackmarlin.money.MoneyColumns.amount(limit, \"NGN\")"), repository);
    }

    @Test
    void comparingAmountsInSeveralCurrenciesFails() {
        Compilation.compile(wallets("    List<Wallet> findByBalanceGreaterThan(Money balance);"))
            .assertError("findByBalanceGreaterThan compares Wallet.balance, which holds amounts in several currencies",
                "Add @InCurrency(\"NGN\") (with your currency) to the component");
    }
}
