package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.otp.InMemoryOneTimeCodeStore;
import dev.blackmarlin.otp.OneTimeCodes;
import org.junit.jupiter.api.Test;

/** Second factors connected after Accounts is built, as `marlin add mfa`'s MfaModule does (ADR 0072). */
class SecondFactorSetupTest {

    private static final String SECRET = "test-only-secret-not-for-production-0123456789";

    private final InMemoryAccountStore store = new InMemoryAccountStore();

    @Test
    void accountsWithoutSecondFactorsNameTheCommandThatAddsThem() {
        Accounts accounts = Accounts.builder(store, store).secret(SECRET).build();
        assertFalse(accounts.hasSecondFactors());
        IllegalStateException error = assertThrows(IllegalStateException.class, accounts::mfa);
        assertTrue(error.getMessage().contains("marlin add mfa"), error.getMessage());
        Account ada = accounts.register("ada@example.com", "correct horse battery");
        assertInstanceOf(Accounts.Tokens.class, accounts.signIn("ada@example.com", "correct horse battery"));

        accounts.secondFactors(new SecondFactorSetup(new InMemorySecondFactorStore(), null, null));
        assertTrue(accounts.hasSecondFactors());
        assertFalse(accounts.mfa().status(ada.id()).totp());
    }

    @Test
    void secondFactorsSetUpTwiceNameTheLineToDelete() {
        Accounts accounts = Accounts.builder(store, store).secret(SECRET)
            .secondFactors(new InMemorySecondFactorStore(), null).build();
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> accounts.secondFactors(new SecondFactorSetup(new InMemorySecondFactorStore(), null, null)));
        assertTrue(error.getMessage().contains("delete .secondFactors(...) from AccountsModule"), error.getMessage());
    }

    @Test
    void aCodeSenderNeedsOneTimeCodes() {
        CodeSender sender = (account, channel, to, code, validFor) -> { };
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> new SecondFactorSetup(new InMemorySecondFactorStore(), null, sender));
        assertTrue(error.getMessage().contains("OneTimeCodes"), error.getMessage());
        new SecondFactorSetup(new InMemorySecondFactorStore(), OneTimeCodes.builder(new InMemoryOneTimeCodeStore()).build(), sender);
    }
}
