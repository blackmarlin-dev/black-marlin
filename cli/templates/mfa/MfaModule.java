package {{basePkg}}.mfa;

import dev.blackmarlin.accounts.DatabaseSecondFactorStore;
import dev.blackmarlin.accounts.SecondFactorSetup;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.otp.DatabaseOneTimeCodeStore;
import dev.blackmarlin.otp.OneTimeCodes;
{{dbModuleImport}}
/**
 * Second factors for accounts: authenticator apps and recovery codes, and codes by email or SMS
 * once there's a CodeSender. marlin-accounts connects the setup to Accounts as the app starts, so
 * AccountsModule doesn't change. TOTP secrets and phones are encrypted with marlin.encryption keys.
 * Authenticator apps show marlin.accounts.second-factor.issuer (default: app.name) next to the
 * account. Added by `marlin add mfa`; `marlin remove mfa` takes it out.
 */
@Module(imports = {AccountsModule.class, {{dbModule}}.class}, controllers = MfaController.class)
public final class MfaModule {

    /**
     * Factors in the database, and the one-time codes sent by email or SMS. To offer codes by email,
     * add a Mailer parameter and pass a sender instead of null:
     * <pre>{@code
     * CodeSender.email((account, code, validFor) -> mailer.send(Email.to(account.email())
     *     .subject("Your sign-in code").text("Your code is " + code + ". It works for " + validFor.toMinutes() + " minutes.")))
     * }</pre>
     */
    @Provides
    static SecondFactorSetup secondFactors(Db db, Config config) {
        OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
        return new SecondFactorSetup(new DatabaseSecondFactorStore(db), codes, null);
    }
}
