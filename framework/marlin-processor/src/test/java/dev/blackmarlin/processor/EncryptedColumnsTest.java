package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Encrypt components: the generated encryption, index and checks, and each build error. */
class EncryptedColumnsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Json;
        import dev.blackmarlin.data.Query;
        import java.time.LocalDate;
        import java.util.*;
        """;

    private static final String CUSTOMER = """
        @Table("customers")
        public record Customer(
            @Id UUID id,
            String name,
            @Encrypt(searchable = true) String taxId,
            @Encrypt byte[] scan,
            @Encrypt @Json Bank bank) {

            public record Bank(String iban, String bic) {
            }
        }
        """;

    private static Compilation customers(String entity, String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + """
            @Module(providers = Customers.class)
            public final class AppModule {
                @Provides
                static Db db(Config config) {
                    return Db.builder().fromConfig(config, "db").build();
                }
            }
            """);
        sources.put("shop.Customer", IMPORTS + entity);
        sources.put("shop.Customers", IMPORTS + "@Repository\npublic interface Customers extends CrudRepository<Customer, UUID> {\n"
            + body + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void encryptsOnWriteDecryptsOnReadAndSearchesTheIndex() {
        Compilation compilation = customers(CUSTOMER, """
            Optional<Customer> findByTaxId(String taxId);
            List<Customer> findByScanIsNull();
            """);
        compilation.assertSucceeded();
        String impl = compilation.generatedSource("shop.Customers_Impl");
        assertTrue(impl.contains("db.requireEncryption(\"Customer\");"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Columns.decryptString(row, \"tax_id\", \"customers.tax_id\")")
            || impl.contains("dev.blackmarlin.data.Columns.decryptString(row, 3, \"customers.tax_id\")"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Columns.decryptJson(row,"), impl);
        assertTrue(impl.contains("insert into customers (id, name, tax_id, scan, bank, tax_id_index) values (?, ?, ?, ?, ?, ?)"),
            impl);
        assertTrue(impl.contains("values[at++] = dev.blackmarlin.data.Sql.encrypt(row.taxId(), \"customers.tax_id\");"), impl);
        assertTrue(impl.contains("values[at++] = dev.blackmarlin.data.Sql.encrypt(dev.blackmarlin.data.Sql.json(row.bank()),"
            + " \"customers.bank\");"), impl);
        assertTrue(impl.contains("values[at++] = dev.blackmarlin.data.Sql.index(row.taxId(), \"customers.tax_id\");"), impl);
        assertTrue(impl.contains("tax_id_index = ?"), "update rewrites the index: " + impl);
        assertTrue(impl.contains("tax_id_index = excluded.tax_id_index"), "upsert rewrites the index: " + impl);
        assertTrue(impl.contains("select id, name, tax_id, scan, bank from customers where tax_id_index = ?"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Sql.index(taxId, \"customers.tax_id\")"), impl);
        assertTrue(impl.contains("where scan is null"), impl);
        assertFalse(impl.contains("java.util.Map.entry(\"taxId\""), "encrypted columns can't be sorted: " + impl);

        String meta = compilation.generatedSource("shop.Customer_");
        assertTrue(meta.contains("public static final dev.blackmarlin.data.EncryptedProperty<shop.Customer, java.lang.String> taxId =\n"
            + "        new dev.blackmarlin.data.EncryptedProperty<>(\"taxId\", \"tax_id\", \"tax_id_index\", \"customers.tax_id\","
            + " false);"), meta);
        assertTrue(meta.contains("new dev.blackmarlin.data.Encryption.Encrypted(\"customers\", \"id\", java.util.List.of("), meta);
        assertTrue(meta.contains("new dev.blackmarlin.data.Encryption.Field(\"scan\", null)"), meta);
        assertFalse(meta.contains("PROPERTIES = java.util.List.of(id, name, taxId"), "not sortable: " + meta);
    }

    @Test
    void onlyStringsBytesAndJsonAreEncrypted() {
        customers("@Table(\"customers\") public record Customer(@Id UUID id, @Encrypt LocalDate born) {}", "")
            .assertError("Customer.born is @Encrypt, which takes a String, byte[] or @Json component, not java.time.LocalDate",
                "Store it as a String, or mark it @Json.");
    }

    @Test
    void theIdAndBookkeepingColumnsStayPlain() {
        customers("@Table(\"customers\") public record Customer(@Id @Encrypt String id) {}", "")
            .assertError("Customer.id can't be @Encrypt: Black Marlin reads and compares it as the @Id.");
    }

    @Test
    void searchingNeedsSearchable() {
        customers("@Table(\"customers\") public record Customer(@Id UUID id, @Encrypt String taxId) {}",
            "List<Customer> findByTaxId(String taxId);")
            .assertError("findByTaxId searches taxId, which is @Encrypt without searchable = true. Add searchable = true");
    }

    @Test
    void encryptedValuesAreOnlyMatchedExactly() {
        customers(CUSTOMER, "List<Customer> findByTaxIdStartingWith(String prefix);")
            .assertError("findByTaxIdStartingWith compares taxId, which is @Encrypt. Encrypted values can only be matched exactly");
        customers(CUSTOMER, "List<Customer> findByTaxIdIgnoreCase(String taxId);")
            .assertError("findByTaxIdIgnoreCase compares taxId, which is @Encrypt.");
    }

    @Test
    void encryptedValuesCantBeSorted() {
        customers(CUSTOMER, "List<Customer> findByNameOrderByTaxId(String name);")
            .assertError("findByNameOrderByTaxId orders by taxId, which is @Encrypt, so the database can't sort it.");
    }

    @Test
    void theIndexColumnMustBeFree() {
        customers("@Table(\"customers\") public record Customer(@Id UUID id, @Encrypt(searchable = true) String taxId,"
            + " byte[] taxIdIndex) {}", "")
            .assertError("Customer maps two components to column tax_id_index");
    }

    @Test
    void queryResultsDontDecrypt() {
        customers(CUSTOMER, """
            @Query("select id, tax_id from customers")
            List<Row> rows();

            record Row(UUID id, @Encrypt String taxId) {
            }
            """)
            .assertError("Row.taxId is @Encrypt, but only entities decrypt their columns. Return Customer from the query");
    }
}
