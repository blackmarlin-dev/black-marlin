package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.Mfa;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.RateLimit;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.validation.NotBlank;
import java.time.Instant;
import java.util.List;

/**
 * The signed-in account's second factors: an authenticator app, codes by email or SMS, and
 * recovery codes. Once an account has one, sign-in asks for it (see AccountsController).
 * <ul>
 *   <li>Authenticator app: POST /auth/me/mfa/totp returns a secret and an otpauth:// URI to show
 *       as a QR code; POST the code the app shows to /auth/me/mfa/totp/confirm.
 *   <li>Turning a factor on for the first time returns ten recovery codes. Show them once: only
 *       their hashes are kept.
 *   <li>Turning factors off, and new recovery codes, need a second factor in the last 10 minutes.
 * </ul>
 * TOTP secrets and phones are encrypted with marlin.data.encryption keys: make one per profile with
 * `marlin secrets set marlin.data.encryption.keys.k1 --generate --profile <profile>` (tests get a
 * random one). Codes by email and SMS need a CodeSender in AccountsModule. Added by `marlin add accounts`.
 */
@Controller("/auth/me/mfa")
@Authenticated
public class MfaController {

    public record ConfirmRequest(@NotBlank String code) {
    }

    public record PhoneRequest(@NotBlank String phone) {
    }

    public record ConfirmPhoneRequest(@NotBlank String phone, @NotBlank String code) {
    }

    /** New recovery codes to show once, or empty when the account keeps its existing ones. */
    public record RecoveryCodes(List<String> recoveryCodes) {
    }

    public record CodeSent(Instant expiresAt) {
    }

    private final Mfa mfa;

    public MfaController(Accounts accounts) {
        this.mfa = accounts.mfa();
    }

    @Get
    public Mfa.Status status(@CurrentUser Principal caller) {
        return mfa.status(caller.subject());
    }

    @Post("/totp")
    @RateLimit(requests = 10, per = "PT15M")
    public Mfa.TotpSetup startTotp(@CurrentUser Principal caller) {
        return mfa.startTotp(caller.subject());
    }

    @Post("/totp/confirm")
    @RateLimit(requests = 10, per = "PT15M")
    public RecoveryCodes confirmTotp(@CurrentUser Principal caller, @Body ConfirmRequest request) {
        return new RecoveryCodes(mfa.confirmTotp(caller.subject(), request.code()));
    }

    @Delete("/totp")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableTotp(@CurrentUser Principal caller) {
        mfa.disableTotp(caller.subject());
    }

    @Post("/email")
    public RecoveryCodes enableEmailCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(mfa.enableEmailCodes(caller.subject()));
    }

    @Delete("/email")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableEmailCodes(@CurrentUser Principal caller) {
        mfa.disableEmailCodes(caller.subject());
    }

    @Post("/sms")
    @RateLimit(requests = 5, per = "PT15M")
    public CodeSent startSms(@CurrentUser Principal caller, @Body PhoneRequest request) {
        return new CodeSent(mfa.startSms(caller.subject(), request.phone()));
    }

    @Post("/sms/confirm")
    @RateLimit(requests = 10, per = "PT15M")
    public RecoveryCodes confirmSms(@CurrentUser Principal caller, @Body ConfirmPhoneRequest request) {
        return new RecoveryCodes(mfa.confirmSms(caller.subject(), request.phone(), request.code()));
    }

    @Delete("/sms")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableSms(@CurrentUser Principal caller) {
        mfa.disableSms(caller.subject());
    }

    /** Replaces the recovery codes, such as after using several. */
    @Post("/recovery-codes")
    @SecondFactor(within = "PT10M")
    public RecoveryCodes newRecoveryCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(mfa.newRecoveryCodes(caller.subject()));
    }
}
