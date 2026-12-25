package {{pkg}};

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.Mfa;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.RateLimit;
import dev.blackmarlin.annotations.RateLimit.By;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.security.Sessions;

/**
 * Second factors: an authenticator app, codes by email or SMS, and recovery codes.
 * <ul>
 *   <li>Setting one up: POST /auth/me/mfa/totp returns a secret and an otpauth:// URI to show as a
 *       QR code; POST the code the app shows to /auth/me/mfa/totp/confirm. Turning a factor on for
 *       the first time returns ten recovery codes. Show them once: only their hashes are kept.
 *   <li>Signing in: an account with a second factor gets {@code challenge} and {@code methods}
 *       from /auth/sign-in (or /auth/session) instead of tokens; post the challenge with a code to
 *       /auth/sign-in/second-factor (or /auth/session/second-factor).
 *   <li>Step-up: routes with {@code @SecondFactor(within = ...)} answer 401 with
 *       {@code error="insufficient_user_authentication"} when the second factor is too old; post a
 *       code to /auth/step-up and call again. Turning factors off and new recovery codes need one.
 * </ul>
 * TOTP secrets and phones are encrypted with marlin.encryption keys: make one per profile with
 * `marlin secrets set marlin.encryption.keys.k1 --generate --profile <profile>` (tests get a
 * random one). Codes by email and SMS need a CodeSender in MfaModule. Added by `marlin add mfa`.
 */
@Controller("/auth")
public class MfaController {

    private final Accounts accounts;
    private final Sessions sessions;

    public MfaController(Accounts accounts, Sessions sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    // ------------------------------------------------------------------ signing in

    /** Finishes a token sign-in for an account with a second factor. */
    @Post("/sign-in/second-factor")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.Tokens completeSignIn(@Body SecondFactorRequest request) {
        return accounts.completeSignIn(request.challenge(), request.method(), request.code());
    }

    /** Finishes a session sign-in for an account with a second factor. */
    @Post("/session/second-factor")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.SessionStarted completeSession(@Body SecondFactorRequest request, Context ctx) {
        return accounts.completeSignIn(ctx, request.challenge(), request.method(), request.code());
    }

    /** Sends a sign-in code by email or SMS, for either kind of sign-in. */
    @Post("/sign-in/send-code")
    @Public
    @RateLimit(requests = 5, per = "PT15M", by = By.IP)
    public CodeSent sendSignInCode(@Body SendCodeRequest request) {
        return new CodeSent(accounts.sendSignInCode(request.challenge(), request.method()));
    }

    /**
     * Confirms a second factor again for routes with {@code @SecondFactor(within = ...)}: new
     * tokens for token callers, a new session (and CSRF token) for browsers.
     */
    @Post("/step-up")
    @Authenticated
    @RateLimit(requests = 10, per = "PT5M")
    public Accounts.SignIn stepUp(@CurrentUser Principal caller, @Body StepUpRequest request, Context ctx) {
        return sessions.current(ctx).isPresent()
            ? accounts.stepUp(ctx, caller.subject(), request.method(), request.code())
            : accounts.stepUp(caller.subject(), request.method(), request.code());
    }

    /** Sends a code by email or SMS for /auth/step-up. */
    @Post("/step-up/send-code")
    @Authenticated
    @RateLimit(requests = 5, per = "PT15M")
    public CodeSent sendStepUpCode(@CurrentUser Principal caller, @Body StepUpCodeRequest request) {
        return new CodeSent(accounts.sendStepUpCode(caller.subject(), request.method()));
    }

    // ------------------------------------------------------------------ setting factors up

    @Get("/me/mfa")
    @Authenticated
    public Mfa.Status status(@CurrentUser Principal caller) {
        return accounts.mfa().status(caller.subject());
    }

    @Post("/me/mfa/totp")
    @Authenticated
    @RateLimit(requests = 10, per = "PT15M")
    public Mfa.TotpSetup startTotp(@CurrentUser Principal caller) {
        return accounts.mfa().startTotp(caller.subject());
    }

    @Post("/me/mfa/totp/confirm")
    @Authenticated
    @RateLimit(requests = 10, per = "PT15M")
    public RecoveryCodes confirmTotp(@CurrentUser Principal caller, @Body ConfirmRequest request) {
        return new RecoveryCodes(accounts.mfa().confirmTotp(caller.subject(), request.code()));
    }

    @Delete("/me/mfa/totp")
    @Authenticated
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableTotp(@CurrentUser Principal caller) {
        accounts.mfa().disableTotp(caller.subject());
    }

    @Post("/me/mfa/email")
    @Authenticated
    public RecoveryCodes enableEmailCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(accounts.mfa().enableEmailCodes(caller.subject()));
    }

    @Delete("/me/mfa/email")
    @Authenticated
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableEmailCodes(@CurrentUser Principal caller) {
        accounts.mfa().disableEmailCodes(caller.subject());
    }

    @Post("/me/mfa/sms")
    @Authenticated
    @RateLimit(requests = 5, per = "PT15M")
    public CodeSent startSms(@CurrentUser Principal caller, @Body PhoneRequest request) {
        return new CodeSent(accounts.mfa().startSms(caller.subject(), request.phone()));
    }

    @Post("/me/mfa/sms/confirm")
    @Authenticated
    @RateLimit(requests = 10, per = "PT15M")
    public RecoveryCodes confirmSms(@CurrentUser Principal caller, @Body ConfirmPhoneRequest request) {
        return new RecoveryCodes(accounts.mfa().confirmSms(caller.subject(), request.phone(), request.code()));
    }

    @Delete("/me/mfa/sms")
    @Authenticated
    @SecondFactor(within = "PT10M")
    @Status(204)
    public void disableSms(@CurrentUser Principal caller) {
        accounts.mfa().disableSms(caller.subject());
    }

    /** Replaces the recovery codes, such as after using several. */
    @Post("/me/mfa/recovery-codes")
    @Authenticated
    @SecondFactor(within = "PT10M")
    public RecoveryCodes newRecoveryCodes(@CurrentUser Principal caller) {
        return new RecoveryCodes(accounts.mfa().newRecoveryCodes(caller.subject()));
    }
}
