package dev.blackmarlin.accounts;

import dev.blackmarlin.otp.OneTimeCodes;
import java.util.Objects;

/**
 * Second factors for {@link Accounts}, provided by the app's {@code MfaModule} (ADR 0072). As the
 * app starts, marlin-accounts connects them to its Accounts, so accounts that set one up are asked
 * for it at sign-in. {@code marlin add mfa} writes the module:
 *
 * <pre>{@code
 * @Provides
 * static SecondFactorSetup secondFactors(Db db, Config config) {
 *     return new SecondFactorSetup(new DatabaseSecondFactorStore(db),
 *         OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build(), null);
 * }
 * }</pre>
 *
 * @param store  where each account's factors are kept
 * @param codes  the codes sent by email and SMS; may be null without a {@code sender}
 * @param sender sends those codes; null offers authenticator apps and recovery codes only
 */
public record SecondFactorSetup(SecondFactorStore store, OneTimeCodes codes, CodeSender sender) {

    public SecondFactorSetup {
        Objects.requireNonNull(store, "store");
        if (sender != null && codes == null) {
            throw new IllegalArgumentException("A CodeSender sends one-time codes, so a SecondFactorSetup with one needs"
                + " OneTimeCodes too: pass OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build().");
        }
    }
}
