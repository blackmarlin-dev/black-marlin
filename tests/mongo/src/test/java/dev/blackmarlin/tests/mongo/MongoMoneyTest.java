package dev.blackmarlin.tests.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.money.Currency;
import dev.blackmarlin.money.CurrencyMismatch;
import dev.blackmarlin.money.Money;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.tests.mongo.app.MongoTestModule;
import dev.blackmarlin.tests.mongo.app.Wallet;
import dev.blackmarlin.tests.mongo.app.Wallets;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.List;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Money and Currency in documents (ADR 0083, phase 3). */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
@MarlinTest(MongoTestModule.class)
class MongoMoneyTest {

    @BeforeEach
    void empty(Mongo mongo) {
        mongo.database().getCollection("wallets").deleteMany(new Document());
    }

    @Test
    void moneyRoundTripsAndIsFoundByAmountAndCurrency(Wallets wallets, Mongo mongo) {
        Wallet ada = wallets.insert(new Wallet(null, Money.of("50000.00", "NGN"), Money.of("12.50", "USD"),
            Currency.of("GHS")));
        wallets.insert(new Wallet(null, Money.of("100.00", "NGN"), Money.of("12.50", "EUR"), Currency.of("NGN")));

        assertEquals(ada, wallets.getById(ada.id()));
        Document stored = mongo.database().getCollection("wallets").find(new Document("_id", ada.id())).first();
        assertEquals(new Decimal128(new BigDecimal("50000.00")), stored.get("limit"));
        assertEquals(new Document("amount", new Decimal128(new BigDecimal("12.50"))).append("currency", "USD"),
            stored.get("balance"));
        assertEquals("GHS", stored.get("home"));

        assertEquals(List.of(ada), wallets.findByLimitGreaterThan(Money.of("1000.00", "NGN")));
        assertEquals(List.of(ada), wallets.findByBalance(Money.of("12.50", "USD")));
        assertEquals(List.of(ada), wallets.findByHomeIn(List.of(Currency.of("GHS"), Currency.of("KES"))));
        assertThrows(CurrencyMismatch.class, () -> wallets.findByLimitGreaterThan(Money.of("1.00", "USD")));
    }
}
