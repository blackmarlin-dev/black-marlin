package {{basePkg}}.firebase;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FirebaseAuthenticator;
import dev.blackmarlin.firebase.LimitedUseAppCheck;

/**
 * Firebase (ADR 0063): callers sign in with the ID token the Firebase client SDK gives them,
 * sent as Authorization: Bearer. FirebaseUser.of(principal) reads the uid, email and sign-in
 * provider; roles come from the custom claims in marlin.firebase.auth.roles-claim.
 *
 * Put @UseGuards(AppCheck.class) on a controller or route so only the genuine app gets through,
 * and @UseGuards(LimitedUseAppCheck.class) where each token should work once, such as payments.
 * Added by `marlin add firebase`.
 */
@Module(exports = {FirebaseAuthenticator.class, AppCheck.class, LimitedUseAppCheck.class})
public final class FirebaseModule {

    /**
     * With marlin-accounts and marlin-oauth2, each Firebase user can be an account:
     * .linkAccounts(accounts, new DatabaseExternalIdentityStore(db)) before build().
     */
    @Provides
    static FirebaseAuthenticator firebase(Config config) {
        return FirebaseAuthenticator.builder().fromConfig(config).build();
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
