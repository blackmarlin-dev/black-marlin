package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Money and Currency components stored by generated repositories (ADR 0083, phase 3). */
class MoneyColumnsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Query;
        import dev.blackmarlin.money.Currency;
        import dev.blackmarlin.money.InCurrency;
        import dev.blackmarlin.money.Money;
        import java.math.BigDecimal;
        import java.util.*;
        """;

    private static final String INVOICE = """
        @Table("invoices")
        public record Invoice(
            @Id UUID id,
            @InCurrency("NGN") Money total,
            BigDecimal feeAmount,
            Currency feeCurrency) {
        }
        """;

    private static final String INVOICES = """
        @Repository
        public interface Invoices extends CrudRepository<Invoice, UUID> {
            List<Invoice> findByTotalGreaterThan(Money min);
            List<Invoice> findByFeeCurrencyIn(List<Currency> currencies);

            @Query("total >= :min")
            List<Invoice> atLeast(@InCurrency("NGN") Money min);

            @Query("fee_currency = :currency")
            List<Invoice> chargedIn(Currency currency);
        }
        """;

    private static final String PLAIN = """
        @Repository
        public interface Invoices extends CrudRepository<Invoice, UUID> {
            List<Invoice> findByTotalGreaterThan(Money min);
        }
        """;

    private static final String MODULE = """
        @Module(providers = Invoices.class)
        public final class AppModule {
            @Provides
            static Db db(Config config) {
                return Db.builder().fromConfig(config, "db").build();
            }
        }
        """;

    private static Compilation compile(String invoice, String invoices, List<String> options) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + MODULE);
        sources.put("shop.Invoice", IMPORTS + invoice);
        sources.put("shop.Invoices", IMPORTS + invoices);
        return Compilation.compile(sources, options);
    }

    private static String column(String name, String type, boolean nullable) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": %s, "default": null, "identity": false,\
             "generated": false, "comment": null}""".formatted(name, type, nullable);
    }

    /** Options pointing the build at a snapshot of the invoices table with {@code totalType} for total. */
    private static List<String> schema(String totalType, String draft) throws Exception {
        Path root = Files.createTempDirectory("marlin-money-test");
        Path migrations = Files.createDirectories(root.resolve("db/migration"));
        String migration = "create table invoices (id uuid primary key);\n";
        Files.writeString(migrations.resolve("V1__invoices.sql"), migration);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(migration.getBytes(StandardCharsets.UTF_8)));
        String table = """
            {"schema": "public", "name": "invoices", "columns": [%s, %s, %s, %s], "primaryKey": ["id"], "unique": [],
             "foreignKeys": [], "indexes": []}""".formatted(column("id", "uuid", false), column("total", totalType, false),
            column("fee_amount", "numeric(12,2)", true), column("fee_currency", "character(3)", true));
        Path schema = root.resolve("schema.json");
        Files.writeString(schema, """
            {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__invoices.sql", "sha256": "%s"}],
             "enums": {}, "tables": [%s], "queries": []}
            """.formatted(sha, table));
        List<String> options = new ArrayList<>(List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations));
        if (draft != null) {
            options.add("-Amarlin.draft=" + root.resolve(draft));
        }
        return options;
    }

    @Test
    void moneyInACurrencyIsOneNumericColumnAndCurrencyIsItsCode() {
        Compilation c = compile(INVOICE, INVOICES, List.of());
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Invoices_Impl");
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.money(row.getBigDecimal(\"total\"), \"NGN\")"), impl);
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.amount(entity.total(), \"NGN\")"), impl);
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.currency(row.getString(\"fee_currency\"))"), impl);
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.amount(min, \"NGN\")"), "finders and @Query: " + impl);
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.codes(currencies)"), impl);
        assertTrue(impl.contains("dev.blackmarlin.money.MoneyColumns.code(currency)"), impl);
        String meta = c.generatedSource("shop.Invoice_");
        assertTrue(meta.contains("v -> dev.blackmarlin.money.MoneyColumns.amount(v, \"NGN\")"), meta);
        assertTrue(meta.contains("dev.blackmarlin.money.Currency::of, dev.blackmarlin.money.MoneyColumns::code"), meta);
    }

    @Test
    void moneyWithoutACurrencyNamesBothFixes() {
        compile(INVOICE.replace("@InCurrency(\"NGN\") Money total", "Money total"), "@Repository\n"
            + "public interface Invoices extends CrudRepository<Invoice, UUID> {\n}", List.of())
            .assertError("Invoice.total is Money, which needs a currency to be stored in one column.",
                "Add @InCurrency(\"NGN\") (with your currency) for a numeric column of total.",
                "use two components, BigDecimal totalAmount and Currency totalCurrency, in columns total_amount and"
                    + " total_currency.");
    }

    @Test
    void aQueryParameterInMoneyNeedsACurrency() {
        compile(INVOICE, INVOICES.replace("atLeast(@InCurrency(\"NGN\") Money min)", "atLeast(Money min)"), List.of())
            .assertError("@Query on atLeast binds Money min, but a column holds an amount in one currency.",
                "or pass min.amount() as a BigDecimal.");
    }

    @Test
    void aBadCurrencyCodeFails() {
        compile(INVOICE.replace("@InCurrency(\"NGN\")", "@InCurrency(\"naira\")"), "@Repository\n"
            + "public interface Invoices extends CrudRepository<Invoice, UUID> {\n}", List.of())
            .assertError("@InCurrency(\"naira\") on Invoice.total isn't a currency code.");
    }

    @Test
    void theColumnMustKeepTheCurrencysDecimals() throws Exception {
        compile(INVOICE, PLAIN, schema("numeric(19,2)", null)).assertSucceeded();
        compile(INVOICE, PLAIN, schema("numeric", null)).assertSucceeded();
        compile(INVOICE, PLAIN, schema("numeric(12,0)", null))
            .assertError("invoices.total is numeric(12,0), but Invoice.total is in NGN, which has 2 decimals.",
                "Change the column to numeric(19,2) in a new migration");
        compile(INVOICE, PLAIN, schema("double precision", null))
            .assertError("Invoice.total (Money) maps to invoices.total, which is double precision.");
    }

    @Test
    void precisionOnMoneyKeepsTheCurrencysDecimals() throws Exception {
        compile(INVOICE.replace("@InCurrency(\"NGN\") Money total", "@Column(precision = 12, scale = 0) @InCurrency(\"NGN\")"
            + " Money total"), INVOICES, List.of())
            .assertError("@Column(precision = 12, scale = 0) on Invoice.total drops decimals NGN has: it has 2.");
    }

    @Test
    void aDraftWritesTheCurrencysDecimals() throws Exception {
        List<String> options = schema("numeric(12,0)", "draft.sql");
        compile(INVOICE, PLAIN, options).assertSucceeded();
        String draft = Files.readString(Path.of(options.getLast().substring("-Amarlin.draft=".length())));
        assertTrue(draft.contains("alter table invoices alter column total type numeric(19,2);"), draft);
    }

    // ------------------------------------------------------------------ double money (ADR 0083, section 8)

    @Test
    void aDoubleNamedLikeMoneyWarnsInEntitiesAndBodies() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Item", IMPORTS + """
            @Table("items")
            public record Item(@Id UUID id, double unitPrice, Double shippingFee, double weight,
                               @SuppressWarnings("marlin:money") double bonusTotal) {
            }
            """);
        sources.put("shop.Items", IMPORTS + "@Repository\npublic interface Items extends CrudRepository<Item, UUID> {\n}");
        sources.put("shop.Refund", IMPORTS + "public record Refund(String reason, double amount) {\n}");
        sources.put("shop.RefundsController", IMPORTS + """
            @Controller("/refunds")
            @Public
            public class RefundsController {
                @Post
                public String refund(@Body Refund refund) {
                    return refund.reason();
                }

                @Post("/again")
                public String again(@Body Refund refund) {
                    return refund.reason();
                }
            }
            """);
        sources.put("shop.AppModule", IMPORTS + """
            @Module(providers = Items.class, controllers = RefundsController.class)
            public final class AppModule {
                @Provides
                static Db db(Config config) {
                    return Db.builder().fromConfig(config, "db").build();
                }
            }
            """);
        Compilation c = Compilation.compile(sources);
        c.assertSucceeded();
        c.assertWarning("Item.unitPrice is a double, which can't hold amounts such as 0.10 exactly, so sums drift.",
            "Use Money (marlin add money) or BigDecimal. If it isn't money, @SuppressWarnings(\"marlin:money\") hides this.");
        c.assertWarning("Item.shippingFee is a Double");
        c.assertWarning("Refund.amount is a double");
        assertTrue(c.warnings().stream().noneMatch(w -> w.contains("weight") || w.contains("bonusTotal")), c.warnings().toString());
        assertTrue(c.warnings().stream().filter(w -> w.contains("Refund.amount")).count() == 1, c.warnings().toString());
    }
}
