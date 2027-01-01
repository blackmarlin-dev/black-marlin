package dev.blackmarlin.firebase.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FirebaseAuth;
import dev.blackmarlin.firebase.FirebaseAuthenticator;
import dev.blackmarlin.firebase.InMemoryPushTokens;
import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.firebase.LimitedUseAppCheck;
import dev.blackmarlin.security.JwtAuthenticator;

/** Firebase sign-in and App Check as `marlin add firebase` provides them; the tests swap in fakes. */
@Module(controllers = {ShopController.class, PushTokensController.class})
public final class FirebaseTestModule {

    public static final String SECRET = "test-only-secret-not-for-production-0123456789";

    /** The app's own tokens, asked before Firebase: each refuses the other's, and the other still signs in. */
    @Provides
    static JwtAuthenticator appTokens() {
        return JwtAuthenticator.builder().secret(SECRET).build();
    }

    /** As `marlin add firebase` writes it: check-revoked, when on, asks the app's own FirebaseAuth. */
    @Provides
    static FirebaseAuthenticator firebase(Config config, FirebaseAuth auth) {
        return FirebaseAuthenticator.builder().fromConfig(config).users(auth.users()).build();
    }

    @Provides
    static FirebaseAuth firebaseAuth(Config config) {
        return FirebaseAuth.builder().fromConfig(config).build();
    }

    @Provides
    static AppCheck appCheck(Config config) {
        return AppCheck.builder().fromConfig(config).build();
    }

    @Provides
    static LimitedUseAppCheck limitedUse(AppCheck appCheck, Config config) {
        return LimitedUseAppCheck.builder(appCheck).fromConfig(config).build();
    }

    @Provides
    static Push push(Config config) {
        return Push.builder().fromConfig(config).tokens(new InMemoryPushTokens()).build();
    }
}
