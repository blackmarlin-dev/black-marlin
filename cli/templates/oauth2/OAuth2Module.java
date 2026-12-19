package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseOneTimeCodeStore;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.oauth2.DatabaseExternalIdentityStore;
import dev.blackmarlin.oauth2.OAuth2SignIn;
{{dbModuleImport}}
/**
 * Sign-in with the providers under marlin.oauth2.providers (a provider is on when its client-id is
 * set). Each provider identity is linked to one account in marlin_external_identities; the first
 * sign-in creates an account without a password, and an account that already has the email is
 * never linked by email alone. Added by `marlin add oauth2`.
 */
@Module(imports = {AccountsModule.class, {{dbModule}}.class}, controllers = OAuth2Controller.class)
public final class OAuth2Module {

    @Provides
    static OAuth2SignIn oauth2SignIn(Accounts accounts, Db db, Config config) {
        return OAuth2SignIn.builder(accounts, new DatabaseExternalIdentityStore(db), new DatabaseOneTimeCodeStore(db))
            .fromConfig(config)
            .build();
    }
}
