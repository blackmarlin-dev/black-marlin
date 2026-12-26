package com.example.shelf.accounts;

import com.example.shelf.accounts.controller.AccountsController;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.DatabaseSessionStore;
import dev.blackmarlin.accounts.IssuedApiKeys;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.ApiKeyAuthenticator;
import dev.blackmarlin.security.Sessions;
import com.example.shelf.database.DatabaseModule;
/**
 * User accounts with Argon2id passwords. Token sign-in returns a 15-minute access token, signed
 * with auth.jwt-secret so auth/AuthModule's JwtAuthenticator accepts it, and a refresh token that
 * is replaced on every use. Browsers can sign in with a session cookie instead, protected against
 * CSRF. Also issues API keys for services, kept hashed in the database and checked from the
 * X-Api-Key header. `marlin add mfa` adds second factors without changing this module. Added by
 * `marlin add accounts`.
 */
@Module(imports = DatabaseModule.class, controllers = AccountsController.class, exports = {Accounts.class, Sessions.class, IssuedApiKeys.class})
public final class AccountsModule {

    /** Cookie sessions for browsers; also signs in requests that carry the session cookie. */
    @Provides
    static Sessions sessions(Db db, Config config) {
        return Sessions.builder(new DatabaseSessionStore(db)).fromConfig(config).build();
    }

    /** Accounts and refresh tokens in the database; settings from marlin.accounts. */
    @Provides
    static Accounts accounts(Db db, Config config, Sessions sessions) {
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config)
            .sessions(sessions)
            .build();
    }

    /** Issue a key with issuedApiKeys.issue(name, principal, expiresAt); only its hash is stored. */
    @Provides
    static IssuedApiKeys issuedApiKeys(Db db) {
        return new IssuedApiKeys(db);
    }

    @Provides
    static ApiKeyAuthenticator apiKeys(IssuedApiKeys keys) {
        return ApiKeyAuthenticator.builder().store(keys).build();
    }
}
