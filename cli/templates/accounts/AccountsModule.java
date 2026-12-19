package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.accounts.DatabaseOneTimeCodeStore;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.DatabaseSecondFactorStore;
import dev.blackmarlin.accounts.DatabaseSessionStore;
import dev.blackmarlin.accounts.IssuedApiKeys;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.ApiKeyAuthenticator;
import dev.blackmarlin.security.OneTimeCodes;
import dev.blackmarlin.security.Sessions;
{{dbModuleImport}}
/**
 * User accounts with Argon2id passwords. Token sign-in returns a 15-minute access token, signed
 * with auth.jwt-secret so auth/AuthModule's JwtAuthenticator accepts it, and a refresh token that
 * is replaced on every use. Browsers can sign in with a session cookie instead, protected against
 * CSRF. Accounts can add a second factor (MfaController), which sign-in then asks for. Also issues
 * API keys for services, kept hashed in the database and checked from the X-Api-Key header. Added
 * by `marlin add accounts`.
 */
@Module(imports = {{dbModule}}.class, controllers = {AccountsController.class, MfaController.class}, exports = {Accounts.class, Sessions.class, IssuedApiKeys.class})
public final class AccountsModule {

    /** Cookie sessions for browsers; also signs in requests that carry the session cookie. */
    @Provides
    static Sessions sessions(Db db, Config config) {
        return Sessions.builder(new DatabaseSessionStore(db)).fromConfig(config).build();
    }

    /**
     * Second factors are kept in the database, with TOTP secrets encrypted. To offer codes by email,
     * add a Mailer parameter and a sender:
     * <pre>{@code
     * .codeSender(CodeSender.email((account, code, validFor) -> mailer.send(Email.to(account.email())
     *     .subject("Your sign-in code").text("Your code is " + code + ". It works for " + validFor.toMinutes() + " minutes."))))
     * }</pre>
     */
    @Provides
    static Accounts accounts(Db db, Config config, Sessions sessions) {
        OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config)
            .sessions(sessions)
            .secondFactors(new DatabaseSecondFactorStore(db), codes)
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
