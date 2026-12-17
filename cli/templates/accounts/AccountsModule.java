package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.IssuedApiKeys;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.ApiKeyAuthenticator;
{{dbModuleImport}}
/**
 * User accounts with Argon2id passwords. Sign-in returns a 15-minute access token, signed with
 * auth.jwt-secret so auth/AuthModule's JwtAuthenticator accepts it, and a refresh token that is
 * replaced on every use. Also issues API keys for services, kept hashed in the database and
 * checked from the X-Api-Key header. Added by `marlin add accounts`.
 */
@Module(imports = {{dbModule}}.class, controllers = AccountsController.class, exports = {Accounts.class, IssuedApiKeys.class})
public final class AccountsModule {

    @Provides
    static Accounts accounts(Db db, Config config) {
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config).build();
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
