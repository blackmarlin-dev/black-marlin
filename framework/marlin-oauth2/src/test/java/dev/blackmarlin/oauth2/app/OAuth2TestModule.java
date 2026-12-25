package dev.blackmarlin.oauth2.app;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.otp.DatabaseOneTimeCodeStore;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.DatabaseSecondFactorStore;
import dev.blackmarlin.accounts.DatabaseSessionStore;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.oauth2.DatabaseExternalIdentityStore;
import dev.blackmarlin.oauth2.OAuth2SignIn;
import dev.blackmarlin.security.JwtAuthenticator;
import dev.blackmarlin.otp.OneTimeCodes;
import dev.blackmarlin.security.Sessions;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Accounts with sign-in through providers, on an in-memory database, as `marlin add oauth2` sets up. */
@Module(controllers = OAuth2Controller.class)
public final class OAuth2TestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:oauth2-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1")
            .encryption(dev.blackmarlin.data.Encryption.random()).build();
        run(db, Accounts.class.getResourceAsStream("marlin_accounts.sql"));
        run(db, Accounts.class.getResourceAsStream("marlin_sessions.sql"));
        run(db, Accounts.class.getResourceAsStream("marlin_mfa.sql"));
        run(db, dev.blackmarlin.otp.OneTimeCodes.class.getResourceAsStream("marlin_one_time_codes.sql"));
        run(db, OAuth2SignIn.class.getResourceAsStream("marlin_oauth2.sql"));
        return db;
    }

    private static void run(Db db, InputStream file) {
        try (InputStream in = file) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Provides
    static Sessions sessions(Db db, Config config) {
        return Sessions.builder(new DatabaseSessionStore(db)).fromConfig(config).build();
    }

    @Provides
    static Accounts accounts(Db db, Config config, Sessions sessions) {
        OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config)
            .sessions(sessions)
            .secondFactors(new DatabaseSecondFactorStore(db), codes)
            .build();
    }

    @Provides
    static OAuth2SignIn oauth2(Accounts accounts, Db db, Config config) {
        return OAuth2SignIn.builder(accounts, new DatabaseExternalIdentityStore(db), new DatabaseOneTimeCodeStore(db))
            .fromConfig(config).build();
    }

    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder().fromConfig(config, "auth").build();
    }
}
