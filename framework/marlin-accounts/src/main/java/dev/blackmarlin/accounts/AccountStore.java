package dev.blackmarlin.accounts;

import java.util.Optional;

/** Where {@link Accounts} keeps accounts. {@link InMemoryAccountStore} for tests, {@link DatabaseAccountStore} on Db. */
public interface AccountStore {

    Optional<Account> findById(String id);

    /** By email, already trimmed and lower-cased. */
    Optional<Account> findByEmail(String email);

    /** Adds the account; false when another account has its email. */
    boolean create(Account account);

    /** Replaces the stored account with the same id. */
    void update(Account account);

    /** Adds one to the account's wrong-password count, atomically, and returns the new count. */
    int recordFailedSignIn(String id);
}
