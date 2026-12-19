package dev.blackmarlin.accounts;

import java.util.List;
import java.util.Optional;

/**
 * Where {@link Accounts} keeps second factors and recovery codes. {@link InMemorySecondFactorStore}
 * for tests; {@link DatabaseSecondFactorStore} encrypts the TOTP secret and phone on Db.
 */
public interface SecondFactorStore {

    Optional<SecondFactors> find(String accountId);

    /** Adds or replaces the account's factors. */
    void save(SecondFactors factors);

    /**
     * Records that a TOTP step signed in, only if it is later than the last one. Must be atomic:
     * of two requests with the same code, exactly one gets true.
     */
    boolean useTotpStep(String accountId, long step);

    /** Replaces the account's recovery codes with these SHA-256 hashes. */
    void replaceRecoveryCodes(String accountId, List<String> hashes);

    /** Marks a recovery code used, only if it is unused. Atomic, like {@link #useTotpStep}. */
    boolean useRecoveryCode(String accountId, String hash);

    int recoveryCodesLeft(String accountId);

    /** Removes the account's factors and recovery codes. */
    void delete(String accountId);
}
