package dev.blackmarlin.accounts.app;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.otp.DatabaseOneTimeCodeStore;
import dev.blackmarlin.accounts.DatabaseSecondFactorStore;
import dev.blackmarlin.accounts.SecondFactorSetup;
import dev.blackmarlin.otp.OneTimeCodes;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.DatabaseSessionStore;
import dev.blackmarlin.accounts.IssuedApiKeys;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.ApiKeyAuthenticator;
import dev.blackmarlin.security.JwtAuthenticator;
import dev.blackmarlin.security.Sessions;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** What `marlin add accounts` generates, on an in-memory database, plus issued API keys. */
@Module(controllers = {AccountsController.class, MfaController.class, ApiKeysController.class})
public final class AccountsTestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:accounts-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1")
            .encryption(dev.blackmarlin.data.Encryption.random()).build();
        for (String file : new String[] {"accounts/marlin_accounts.sql", "accounts/marlin_sessions.sql", "accounts/marlin_mfa.sql",
            "otp/marlin_one_time_codes.sql"}) {
            try (InputStream in = Accounts.class.getResourceAsStream("/dev/blackmarlin/" + file)) {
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
        return db;
    }

    @Provides
    static Sessions sessions(Db db, Config config) {
        return Sessions.builder(new DatabaseSessionStore(db)).fromConfig(config).build();
    }

    @Provides
    static SentCodes sentCodes() {
        return new SentCodes();
    }

    /** As `marlin add accounts` writes it: no second factors here. */
    @Provides
    static Accounts accounts(Db db, Config config, Sessions sessions) {
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config)
            .sessions(sessions)
            .build();
    }

    /** As `marlin add mfa`'s MfaModule provides it; AccountsFeature connects it to Accounts as the app starts. */
    @Provides
    static SecondFactorSetup secondFactors(Db db, Config config, SentCodes sent) {
        OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
        return new SecondFactorSetup(new DatabaseSecondFactorStore(db), codes, sent);
    }

    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder().fromConfig(config, "auth").build();
    }

    @Provides
    static RecordedAudit audit() {
        return new RecordedAudit();
    }

    @Provides
    static IssuedApiKeys issuedKeys(Db db) {
        return new IssuedApiKeys(db);
    }

    @Provides
    static ApiKeyAuthenticator apiKeys(IssuedApiKeys keys) {
        return ApiKeyAuthenticator.builder().store(keys).build();
    }
}
