package dev.blackmarlin.money.app;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.money.Currencies;
import dev.blackmarlin.money.Currency;
import dev.blackmarlin.money.InCurrency;
import dev.blackmarlin.money.MaxMoney;
import dev.blackmarlin.money.MinMoney;
import dev.blackmarlin.money.Money;
import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.Positive;
import java.util.List;

/** Money in request and response bodies, with each money check. */
@Public
@Controller("/wallets")
public class Wallets {

    public record Deposit(@InCurrency("NGN") @Positive Money amount) {
    }

    public record Transfer(
        @NotNull @MinMoney("1.00") @MaxMoney("5000000.00") @Currencies({"NGN", "USD"}) Money amount,
        Money fee) {
    }

    public record Split(List<Money> parts, Currency currency) {
    }

    @Post("/deposits")
    public Deposit deposit(@Body Deposit deposit) {
        return deposit;
    }

    @Post("/transfers")
    public Transfer transfer(@Body Transfer transfer) {
        return transfer;
    }

    @Get("/split")
    public Split split() {
        Money bill = Money.of("100.00", "NGN");
        return new Split(bill.split(3), bill.currency());
    }
}
