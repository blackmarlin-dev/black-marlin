package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.money.Currency;
import dev.blackmarlin.money.InCurrency;
import dev.blackmarlin.money.Money;
import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import org.bson.types.ObjectId;

/** Money in one currency (a Decimal128), in any currency ({amount, currency}), and a Currency (its code). */
@Document("wallets")
public record Wallet(@Id ObjectId id, @InCurrency("NGN") Money limit, Money balance, Currency home) {
}
