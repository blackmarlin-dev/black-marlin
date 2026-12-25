package dev.blackmarlin.accounts.app;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.Mfa;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.validation.NotBlank;
import java.time.Instant;
import java.util.List;

/** The controller `marlin add accounts` writes, without rate limits. */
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

    private final Accounts accounts;

    // Second factors are connected after controllers are made, so they're looked up per request.
    public MfaController(Accounts accounts) {
        this.accounts = accounts;
    }

    @Get
    public Mfa.Status status(@CurrentUser Principal caller) {
        return accounts.mfa().status(caller.subject());
    }

    @Post("/totp")
    public Mfa.TotpSetup startTotp(@CurrentUser Principal caller) {
        return accounts.mfa().startTotp(caller.subject());
    }

    @Post("/totp/confirm")
    public RecoveryCodes confirmTotp(@CurrentUser Principal caller, @Body ConfirmRequest request) {
        return new RecoveryCodes(accounts.mfa().confirmTotp(caller.subject(), request.code()));
    }

    @Delete("/totp")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableTotp(@CurrentUser Principal caller) {
        accounts.mfa().disableTotp(caller.subject());
    }

    @Post("/email")
    public RecoveryCodes enableEmailCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(accounts.mfa().enableEmailCodes(caller.subject()));
    }

    @Delete("/email")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableEmailCodes(@CurrentUser Principal caller) {
        accounts.mfa().disableEmailCodes(caller.subject());
    }

    @Post("/sms")
    public CodeSent startSms(@CurrentUser Principal caller, @Body PhoneRequest request) {
        return new CodeSent(accounts.mfa().startSms(caller.subject(), request.phone()));
    }

    @Post("/sms/confirm")
    public RecoveryCodes confirmSms(@CurrentUser Principal caller, @Body ConfirmPhoneRequest request) {
        return new RecoveryCodes(accounts.mfa().confirmSms(caller.subject(), request.phone(), request.code()));
    }

    @Delete("/sms")
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableSms(@CurrentUser Principal caller) {
        accounts.mfa().disableSms(caller.subject());
    }

    /** Replaces the recovery codes, such as after using several. */
    @Post("/recovery-codes")
    @SecondFactor(within = "PT10M")
    public RecoveryCodes newRecoveryCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(accounts.mfa().newRecoveryCodes(caller.subject()));
    }
}
