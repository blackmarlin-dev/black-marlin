package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MongoMigrationsTest {
    private static Map<String, String> sources(String migration) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.CreateOrders", """
            package shop;
            import com.mongodb.client.MongoDatabase;
            import dev.blackmarlin.mongo.Migration;
            import dev.blackmarlin.mongo.MongoMigration;
            @Migration(version = 1, description = "create orders")
            public final class CreateOrders implements MongoMigration {
                @Override public void migrate(MongoDatabase database) {
                    database.createCollection("orders");
                }
            }
            """);
        if (migration != null) {
            sources.put("shop.OtherMigration", migration);
        }
        return sources;
    }

    @Test
    void generatesProviderWithOrderedMetadataAndSourceChecksum() {
        var compilation = Compilation.compile(sources(null));
        compilation.assertSucceeded();

        String service = compilation.resource("META-INF/services/dev.blackmarlin.mongo.MongoMigrationProvider");
        assertTrue(service.startsWith("shop.CreateOrders_MongoMigrationProvider_"), service);
        String provider = service.strip();
        String generated = compilation.generatedSource(provider);
        assertTrue(generated.contains("new dev.blackmarlin.mongo.MongoMigrationDefinition(1, \"create orders\", "), generated);
        assertTrue(generated.contains("MongoMigrationDefinition.checksum(shop.CreateOrders.class)"), generated);
        assertTrue(generated.contains("new shop.CreateOrders()"), generated);
        assertFalse(service.contains("\n\n"), service);
    }

    @Test
    void migrationVersionsMustBeUnique() {
        var other = "package shop; import com.mongodb.client.MongoDatabase; "
            + "import dev.blackmarlin.mongo.*; @Migration(version=1, description=\"duplicate\") "
            + "public final class OtherMigration implements MongoMigration { "
            + "public void migrate(MongoDatabase database) {} }";
        Compilation.compile(sources(other)).assertError("version 1 is already used", "Give OtherMigration the next unused version");
    }

    @Test
    void migrationNeedsPositiveVersionAndDescription() {
        Compilation.compile("shop.Bad", "package shop; import com.mongodb.client.MongoDatabase; "
            + "import dev.blackmarlin.mongo.*; @Migration(version=0, description=\" \") "
            + "public final class Bad implements MongoMigration { public void migrate(MongoDatabase database) {} }")
            .assertError("version must be a positive integer", "starting at 1");
        Compilation.compile("shop.Bad", "package shop; import com.mongodb.client.MongoDatabase; "
            + "import dev.blackmarlin.mongo.*; @Migration(version=1, description=\" \") "
            + "public final class Bad implements MongoMigration { public void migrate(MongoDatabase database) {} }")
            .assertError("description must not be blank", "Describe the database change");
    }

    @Test
    void migrationMustImplementTheRuntimeContractAndHavePublicNoArgConstructor() {
        Compilation.compile("shop.Bad", "package shop; import dev.blackmarlin.mongo.Migration; "
            + "@Migration(version=1, description=\"bad\") public final class Bad {}")
            .assertError("must implement MongoMigration", "migrate(MongoDatabase database)");
        Compilation.compile("shop.Bad", "package shop; import com.mongodb.client.MongoDatabase; "
            + "import dev.blackmarlin.mongo.*; @Migration(version=1, description=\"bad\") "
            + "public final class Bad implements MongoMigration { private Bad() {} "
            + "public void migrate(MongoDatabase database) {} }")
            .assertError("needs a public no-argument constructor", "Add `public Bad() {}");
    }

    @Test
    void migrationMustBePublicTopLevelConcreteAndNonGeneric() {
        Compilation.compile("shop.Bad", "package shop; import com.mongodb.client.MongoDatabase; "
            + "import dev.blackmarlin.mongo.*; @Migration(version=1, description=\"bad\") "
            + "abstract class Bad implements MongoMigration { public void migrate(MongoDatabase database) {} }")
            .assertError("public, concrete, top-level, non-generic", "Make Bad public");
    }
}
