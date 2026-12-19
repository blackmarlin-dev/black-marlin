package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Encryption;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.tests.data.app.Customer;
import dev.blackmarlin.tests.data.app.Customer_;
import dev.blackmarlin.tests.data.app.Customers;
import dev.blackmarlin.tests.data.app.Customers_Impl;
import dev.blackmarlin.tests.data.app.DataTestModule;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @Encrypt on Postgres: what the table holds, search, rotation, and values that don't belong. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class EncryptionTest {

    private static final byte[] K1 = Encryption.generate();
    private static final byte[] K2 = Encryption.generate();
    private static final byte[] INDEX = Encryption.generate();

    @BeforeEach
    void empty(Db db) {
        db.update("delete from customers");
    }

    private static Db db(Config config, Encryption keys) {
        return Db.builder().url(config.require("db.url")).user(config.get("db.user").orElse(null))
            .password(config.get("db.password").orElse(null)).poolSize(2).encryption(keys).build();
    }

    private static byte[] stored(Db db, String column, Object id) {
        // A list, since the value may be null.
        return db.query("select " + column + " from customers where id = ?", row -> row.getBytes(1), id).getFirst();
    }

    @Test
    void theTableHoldsCiphertextAndReadsGiveThePlainValue(Customers customers, Db db) {
        Customer saved = customers.insert(new Customer(null, "Ada", "GB-123-456", "scan".getBytes(StandardCharsets.UTF_8),
            new Customer.Bank("GB33BUKB20201555555555", "BUKBGB22")));

        Customer read = customers.getById(saved.id());
        assertEquals("GB-123-456", read.taxId());
        assertArrayEquals("scan".getBytes(StandardCharsets.UTF_8), read.scan());
        assertEquals(new Customer.Bank("GB33BUKB20201555555555", "BUKBGB22"), read.bank());

        byte[] taxId = stored(db, "tax_id", saved.id());
        assertFalse(new String(taxId, StandardCharsets.ISO_8859_1).contains("GB-123-456"), "no plaintext in the table");
        assertFalse(new String(stored(db, "bank", saved.id()), StandardCharsets.ISO_8859_1).contains("GB33"));
        Customer twin = customers.insert(Customer.of("Ada's twin", "GB-123-456"));
        assertFalse(java.util.Arrays.equals(taxId, stored(db, "tax_id", twin.id())), "a random nonce per value");
        assertArrayEquals(stored(db, "tax_id_index", saved.id()), stored(db, "tax_id_index", twin.id()),
            "the blind index of equal values is equal");

        Customer nameless = customers.insert(Customer.of("Bob", null));
        assertNull(customers.getById(nameless.id()).taxId());
        assertNull(stored(db, "tax_id_index", nameless.id()), "null stays null");
    }

    @Test
    void exactSearchGoesThroughTheIndex(Customers customers) {
        Customer ada = customers.insert(Customer.of("Ada", "GB-1"));
        customers.insert(Customer.of("Bob", "GB-2"));
        assertEquals("Ada", customers.findByTaxId("GB-1").orElseThrow().name());
        assertTrue(customers.findByTaxId("GB-3").isEmpty());
        assertEquals(List.of("Bob"), customers.select().where(Customer_.taxId.eq("GB-2")).list().stream()
            .map(Customer::name).toList());

        Customer moved = customers.update(new Customer(ada.id(), "Ada", "GB-9", null, new Customer.Bank("X", "Y")));
        assertTrue(customers.findByTaxId("GB-1").isEmpty(), "update rewrote the index");
        assertEquals(moved.id(), customers.findByTaxId("GB-9").orElseThrow().id());
        assertEquals(List.of("Ada"), customers.findByBankIsNotNull().stream().map(Customer::name).toList());

        IllegalStateException notSearchable = assertThrows(IllegalStateException.class, () -> Customer_.scan.eq(new byte[0]));
        assertTrue(notSearchable.getMessage().contains("scan is @Encrypt without searchable = true"), notSearchable.getMessage());
    }

    @Test
    void decryptedValuesAreMaskedOnTheWayOutUnlessTheCallerMaySeeThem(Customers customers, TestClient client) {
        Customer ada = customers.insert(Customer.of("Ada", "GB-123-456"));
        TestResponse masked = client.as(TestUser.of("support")).get("/customers/" + ada.id());
        assertEquals(200, masked.status(), masked.body());
        assertEquals("******56", masked.json(Map.class).get("taxId"));
        TestResponse shown = client.as(TestUser.of("billing").permissions("customers.read-pii")).get("/customers/" + ada.id());
        assertEquals(200, shown.status(), shown.body());
        assertEquals("GB-123-456", shown.json(Map.class).get("taxId"));
    }

    @Test
    void aValueCopiedToAnotherColumnDoesntDecrypt(Customers customers, Db db) {
        Customer ada = customers.insert(new Customer(null, "Ada", "GB-1", "scan".getBytes(StandardCharsets.UTF_8), null));
        db.update("update customers set scan = tax_id where id = ?", ada.id());
        DataException moved = assertThrows(DataException.class, () -> customers.getById(ada.id()));
        assertTrue(moved.getMessage().contains("A value in customers.scan doesn't decrypt with key test: it was changed, copied"
            + " from another column"), moved.getMessage());
    }

    @Test
    void rotationKeepsOldRowsReadableUntilReencryptMovesThem(Config config) {
        Db before = db(config, Encryption.of(Map.of("k1", K1), "k1", INDEX));
        Db during = db(config, Encryption.of(Map.of("k1", K1, "k2", K2), "k2", INDEX));
        Db after = db(config, Encryption.of(Map.of("k2", K2), "k2", INDEX));
        try {
            Customers old = new Customers_Impl(before);
            Customer ada = old.insert(Customer.of("Ada", "GB-1"));
            Customers rotated = new Customers_Impl(during);
            Customer bob = rotated.insert(Customer.of("Bob", "GB-2"));
            assertEquals("GB-1", rotated.getById(ada.id()).taxId(), "the old key still decrypts");
            assertEquals("k1", new String(stored(during, "tax_id", ada.id()), 2, 2, StandardCharsets.US_ASCII));
            assertEquals("k2", new String(stored(during, "tax_id", bob.id()), 2, 2, StandardCharsets.US_ASCII));

            DataException gone = assertThrows(DataException.class, () -> new Customers_Impl(after).getById(ada.id()));
            assertTrue(gone.getMessage().contains("customers.tax_id has a value encrypted with key k1, which isn't under"
                + " marlin.data.encryption.keys (k2). Add it back until Encryption.reencrypt"), gone.getMessage());

            assertEquals(1, Encryption.reencrypt(during, Customer_.ENCRYPTED), "only Ada's tax id was on k1");
            assertEquals(0, Encryption.reencrypt(during, Customer_.ENCRYPTED));
            Customers fresh = new Customers_Impl(after);
            assertEquals("GB-1", fresh.getById(ada.id()).taxId(), "readable without k1 now");
            assertEquals(ada.id(), fresh.findByTaxId("GB-1").orElseThrow().id(), "the index didn't change");
        } finally {
            before.close();
            during.close();
            after.close();
        }
    }

    @Test
    void aNewIndexKeyNeedsAReindex(Config config) {
        Db first = db(config, Encryption.of(Map.of("k1", K1), "k1", INDEX));
        Db second = db(config, Encryption.of(Map.of("k1", K1), "k1", Encryption.generate()));
        try {
            Customer ada = new Customers_Impl(first).insert(Customer.of("Ada", "GB-1"));
            Customers rekeyed = new Customers_Impl(second);
            assertTrue(rekeyed.findByTaxId("GB-1").isEmpty(), "the old index doesn't match the new key");
            assertEquals(1, Encryption.reindex(second, Customer_.ENCRYPTED));
            assertEquals(ada.id(), rekeyed.findByTaxId("GB-1").orElseThrow().id());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void plainValuesAreEncryptedInPlace(Customers customers, Db db) {
        Customer ada = customers.insert(Customer.of("Ada", null));
        db.update("update customers set tax_id_plain = 'GB-7' where id = ?", ada.id());
        assertEquals(1, Encryption.encryptExisting(db, Customer_.ENCRYPTED, "tax_id_plain", "tax_id"));
        assertEquals(0, Encryption.encryptExisting(db, Customer_.ENCRYPTED, "tax_id_plain", "tax_id"));
        assertEquals("GB-7", customers.getById(ada.id()).taxId());
        assertEquals(ada.id(), customers.findByTaxId("GB-7").orElseThrow().id());
    }

    @Test
    void withoutKeysTheRepositoryWontStart(Config config) {
        Db none = db(config, null);
        try {
            ConfigException missing = assertThrows(ConfigException.class, () -> new Customers_Impl(none));
            assertTrue(missing.getMessage().startsWith("Customer has @Encrypt components, but marlin.data.encryption has no keys."
                + " Make one with `marlin secrets set marlin.data.encryption.keys.k1 --generate --profile <profile>`"),
                missing.getMessage());
        } finally {
            none.close();
        }
    }
}
