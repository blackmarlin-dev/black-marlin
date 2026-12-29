package dev.blackmarlin.firebase;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.oauth2.ExternalIdentity;
import dev.blackmarlin.oauth2.ExternalIdentityStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Firebase users as marlin-accounts accounts: the uid is an identity at provider
 * {@code firebase}, linked to one account. Loaded only when the app links accounts, so apps
 * without marlin-accounts don't need it.
 */
final class AccountLink {

    static final String PROVIDER = "firebase";

    private final Accounts accounts;
    private final ExternalIdentityStore identities;

    AccountLink(Accounts accounts, ExternalIdentityStore identities) {
        this.accounts = accounts;
        this.identities = identities;
    }

    /** The account's principal for a verified Firebase sign-in, with the token's claims kept. */
    Principal principal(Principal firebase, Instant now) {
        Map<String, Object> claims = firebase.claims();
        Account account = linked(firebase.subject()).orElseGet(() -> signUp(claims, now));
        if (account.disabled()) {
            throw new HttpStatusException(403, "This account is disabled, so it can't sign in. Ask an administrator to"
                + " enable it.");
        }
        Principal signedIn = accounts.principal(account, List.of(PROVIDER),
            Instant.ofEpochSecond(((Number) claims.get("auth_time")).longValue()));
        Map<String, Object> merged = new HashMap<>(claims);
        merged.putAll(signedIn.claims());
        return new Principal(signedIn.subject(), signedIn.roles(), signedIn.permissions(), merged);
    }

    private Optional<Account> linked(String uid) {
        return identities.find(PROVIDER, uid).map(identity -> accounts.find(identity.accountId()));
    }

    /** A first sign-in: a new account without a password, for a verified email that has none. */
    private Account signUp(Map<String, Object> claims, Instant now) {
        String uid = claims.get("sub").toString();
        String email = Boolean.TRUE.equals(claims.get("email_verified")) && claims.get("email") instanceof String e ? e : null;
        if (email == null) {
            throw new HttpStatusException(403, "This Firebase user has no verified email, so no account can be made for it."
                + " Verify the email in Firebase (sendEmailVerification()), then sign in again.");
        }
        if (accounts.findByEmail(email).isPresent()) {
            throw HttpStatusException.conflict("An account with this email already exists and isn't linked to this Firebase"
                + " user. Sign in to that account and link Firebase to it.");
        }
        Account account;
        try {
            account = accounts.registerWithoutPassword(email);
        } catch (HttpStatusException e) {
            // Registered a moment ago by the same user's other request.
            return linked(uid).orElseThrow(() -> e);
        }
        if (!identities.link(new ExternalIdentity(PROVIDER, uid, account.id(), email, now))) {
            return linked(uid).orElseThrow(() -> HttpStatusException.conflict("This Firebase user is linked to another"
                + " account already."));
        }
        return account;
    }

    void link(String accountId, Map<String, Object> claims, Instant now) {
        accounts.find(accountId);
        String uid = claims.get("sub").toString();
        String email = claims.get("email") instanceof String e ? e : null;
        if (!identities.link(new ExternalIdentity(PROVIDER, uid, accountId, email, now))) {
            throw HttpStatusException.conflict("This Firebase user, or this account, is linked already. Unlink the"
                + " other first.");
        }
    }
}
