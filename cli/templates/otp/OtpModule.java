package {{basePkg}}.otp;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.otp.DatabaseOneTimeCodeStore;
import dev.blackmarlin.otp.OneTimeCodes;
{{dbModuleImport}}
/**
 * One-time codes, such as confirming an email address, a phone number or a payment. Inject
 * OneTimeCodes, issue a code for a purpose and a subject, send it yourself, and verify what the
 * user types:
 * <pre>{@code
 * OneTimeCodes.Issued issued = codes.issue("verify-email", userId);   // issued.code(): "482913"
 * mailer.send(Email.to(address).subject("Your code").text("Your code is " + issued.code()));
 * boolean ok = codes.verify("verify-email", userId, submitted);       // true once; then it's gone
 * }</pre>
 * One live code per purpose and subject, kept as a salted hash in marlin_one_time_codes; settings
 * under marlin.one-time-codes. Added by `marlin add otp`; `marlin remove otp` takes it out.
 */
@Module(imports = {{dbModule}}.class, exports = OneTimeCodes.class)
public final class OtpModule {

    @Provides
    static OneTimeCodes oneTimeCodes(Db db, Config config) {
        return OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
    }
}
