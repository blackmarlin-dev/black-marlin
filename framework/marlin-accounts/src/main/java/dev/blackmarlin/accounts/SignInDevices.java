package dev.blackmarlin.accounts;

import java.util.List;

/**
 * What the caller's device has to say about a sign-in (ADR 0059). marlin-devices implements it
 * and connects it to {@link Accounts} as the app starts; apps don't call it.
 */
public interface SignInDevices {

    /** What the device asks of a sign-in. */
    enum Ask {
        /** Ask for the account's second factor, if it has one. */
        AS_USUAL,
        /** A trusted device: sign in without the second factor. */
        SKIP_SECOND_FACTOR,
        /** A new device: ask for a second factor, and an emailed code when the account has none. */
        SECOND_FACTOR
    }

    /**
     * After the password, or a provider's sign-in, and before anything is issued. Throws to refuse
     * the sign-in, such as on a new device when new devices are blocked.
     *
     * @param account          the account signing in
     * @param hasSecondFactor  whether it has a second factor set up
     * @return what to ask for
     */
    Ask check(Account account, boolean hasSecondFactor);

    /**
     * After sign-in: what it started, so signing the device out ends it.
     *
     * @param account       the account
     * @param family        the refresh-token family, for token sign-in; otherwise null
     * @param sessionIdHash the session's id hash, for a session sign-in; otherwise null
     * @param amr           how it signed in, such as {@code [pwd, otp, mfa]}
     */
    void signedIn(Account account, String family, String sessionIdHash, List<String> amr);
}
