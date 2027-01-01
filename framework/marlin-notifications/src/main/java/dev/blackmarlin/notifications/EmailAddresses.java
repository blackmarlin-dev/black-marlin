package dev.blackmarlin.notifications;

import java.util.Optional;

/**
 * Where an account's emails go: its verified address. With marlin-accounts, the account's email;
 * otherwise the app says, such as from the token's {@code email} claim saved at sign-in.
 */
@FunctionalInterface
public interface EmailAddresses {

    /** The account's verified email address, or empty to skip email for it. */
    Optional<String> of(String account);
}
