package dev.blackmarlin.firebase;

import dev.blackmarlin.access.RolesChanged;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Copies the roles marlin-access grants into each Firebase user's custom claims, so Firebase's
 * security rules see the same roles as the backend ({@code request.auth.token.roles}).
 *
 * <pre>{@code
 * DatabaseAccessSource.builder(db)
 *     .onRolesChanged(RoleClaims.mirror(firebaseAuth.users()))
 *     .build();
 * }</pre>
 *
 * <p>The user's other claims are kept. Clients see the new roles in their next ID token, at once
 * with {@code getIdToken(true)}. When Firebase can't be reached, the Dev UI and the log say so, and
 * the next change to that user's roles copies them all again.
 */
public final class RoleClaims implements RolesChanged {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.firebase");

    private final FirebaseUsers users;
    private final String claim;
    private final dev.blackmarlin.oauth2.ExternalIdentityStore identities;

    private RoleClaims(FirebaseUsers users, String claim, dev.blackmarlin.oauth2.ExternalIdentityStore identities) {
        this.users = users;
        this.claim = claim;
        this.identities = identities;
    }

    /** Into the claim {@code roles}, for apps whose subjects are Firebase uids. */
    public static RoleClaims mirror(FirebaseUsers users) {
        return new RoleClaims(users, "roles", null);
    }

    /** Into this claim instead, such as the one {@code marlin.firebase.auth.roles-claim} names. */
    public RoleClaims claim(String name) {
        return new RoleClaims(users, name, identities);
    }

    /**
     * For apps that link Firebase users to accounts ({@code linkAccounts}): subjects are account
     * ids, and each one's Firebase uid is its {@code firebase} identity. Accounts without one are
     * skipped.
     */
    public RoleClaims linkedAccounts(dev.blackmarlin.oauth2.ExternalIdentityStore identities) {
        return new RoleClaims(users, claim, identities);
    }

    @Override
    public void changed(String subject, List<String> roles) {
        Optional<String> uid = identities == null ? Optional.of(subject) : identities.forAccount(subject).stream()
            .filter(identity -> identity.provider().equals(AccountLink.PROVIDER)).map(identity -> identity.subject())
            .findFirst();
        if (uid.isEmpty()) {
            return;
        }
        try {
            users.mergeClaims(uid.get(), Map.of(claim, roles));
        } catch (HttpStatusException e) {
            users.activity().failed("user-claims", uid.get(), "The roles weren't copied to Firebase: " + e.getMessage());
            LOG.log(System.Logger.Level.WARNING, "Couldn't copy " + subject + "'s roles to Firebase: " + e.getMessage()
                + " The next change to their roles copies them all again.");
        }
    }
}
