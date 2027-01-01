package {{basePkg}}.firebase;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FirebaseAuth;
import dev.blackmarlin.firebase.FirebaseAuthenticator;
import dev.blackmarlin.firebase.LimitedUseAppCheck;

/**
 * Firebase (ADR 0063): callers sign in with the ID token the Firebase client SDK gives them,
 * sent as Authorization: Bearer. FirebaseUser.of(principal) reads the uid, email and sign-in
 * provider; roles come from the custom claims in marlin.firebase.auth.roles-claim.
 *
 * Put @UseGuards(AppCheck.class) on a controller or route so only the genuine app gets through,
 * and @UseGuards(LimitedUseAppCheck.class) where each token should work once, such as payments.
 * Inject FirebaseAuth for custom tokens, session cookies and users (disable, revoke, claims).
 * Added by `marlin add firebase`.
 */
@Module(exports = {FirebaseAuthenticator.class, FirebaseAuth.class, AppCheck.class, LimitedUseAppCheck.class})
public final class FirebaseModule {

    /**
     * With marlin-accounts and marlin-oauth2, each Firebase user can be an account:
     * .linkAccounts(accounts, new DatabaseExternalIdentityStore(db)) before build().
     * users(...) is what marlin.firebase.auth.check-revoked asks when it's on.
     */
    @Provides
    static FirebaseAuthenticator firebase(Config config, FirebaseAuth auth) {
        return FirebaseAuthenticator.builder().fromConfig(config).users(auth.users()).build();
    }

    /** Acts as the project's service account, so calls need FIREBASE_CREDENTIALS, or Google Cloud's own. */
    @Provides
    static FirebaseAuth firebaseAuth(Config config) {
        return FirebaseAuth.builder().fromConfig(config).build();
    }

    @Provides
    static AppCheck appCheck(Config config) {
        return AppCheck.builder().fromConfig(config).build();
    }

    /** Spends each token at Firebase, so it needs FIREBASE_CREDENTIALS, or Google Cloud's own. */
    @Provides
    static LimitedUseAppCheck limitedUseAppCheck(AppCheck appCheck, Config config) {
        return LimitedUseAppCheck.builder(appCheck).fromConfig(config).build();
    }
}
