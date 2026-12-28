package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.money.Currency;
import dev.blackmarlin.money.Money;
import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Repository;
import java.util.List;
import org.bson.types.ObjectId;

@Repository
public interface Wallets extends CrudRepository<Wallet, ObjectId> {
    List<Wallet> findByLimitGreaterThan(Money limit);

    List<Wallet> findByBalance(Money balance);

    List<Wallet> findByHomeIn(List<Currency> homes);
}
