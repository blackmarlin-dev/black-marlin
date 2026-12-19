package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.RateLimit;
import dev.blackmarlin.annotations.RateLimit.By;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.security.Session;
import dev.blackmarlin.security.Sessions;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;
import java.time.Instant;
import java.util.Set;

/**
 * Register and sign in. Two ways to stay signed in; keep the one your clients use and delete the other:
 * <ul>
 *   <li>Tokens, for mobile apps and services: POST /auth/sign-in, then send the access token as
 *       {@code Authorization: Bearer}; when it expires, post the refresh token to /auth/refresh.
 *   <li>A session cookie, for browsers: POST /auth/session sets an HttpOnly cookie and returns a
 *       csrfToken; send it as {@code X-CSRF-Token} with every request that changes things.
 * </ul>
 * Accounts with a second factor (see MfaController) get {@code challenge} and {@code methods}
 * instead of tokens or a session: post the challenge with a code to /auth/sign-in/second-factor
 * (or /auth/session/second-factor). Routes with {@code @SecondFactor(within = ...)} answer 401
 * with {@code error="insufficient_user_authentication"} when the second factor is too old: post a
 * code to /auth/step-up and call again.
 * Sign-in and register are rate limited per client address, on top of the account lockout after
 * repeated wrong passwords and codes. Behind a proxy or load balancer, set marlin.server.trusted-proxies so
 * the limit counts clients, not the proxy. Added by `marlin add accounts`.
 */
@Controller("/auth")
public class AccountsController {

    /** Accounts checks the email and the password length, so both errors come back together. */
    public record RegisterRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 256) String password) {
    }

    public record SignInRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
    }

    /** method is totp, email, sms or recovery, from the sign-in's methods. */
    public record SecondFactorRequest(@NotBlank String challenge, @NotBlank String method, @NotBlank String code) {
    }

    /** method is email or sms. */
    public record SendCodeRequest(@NotBlank String challenge, @NotBlank String method) {
    }

    public record StepUpRequest(@NotBlank String method, @NotBlank String code) {
    }

    public record StepUpCodeRequest(@NotBlank String method) {
    }

    public record CodeSent(Instant expiresAt) {
    }

    /** What callers see of an account: never the password hash. */
    public record AccountView(String id, String email, Set<String> roles, Instant createdAt) {

        static AccountView of(Account account) {
            return new AccountView(account.id(), account.email(), account.roles(), account.createdAt());
        }
    }

    /** The session's CSRF token; the cookie itself is HttpOnly, out of JavaScript's reach. */
    public record SessionView(String csrfToken, Instant expiresAt) {
    }

    private final Accounts accounts;
    private final Sessions sessions;

    public AccountsController(Accounts accounts, Sessions sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @Post("/register")
    @Public
    @RateLimit(requests = 10, per = "PT1H", by = By.IP)
    @Status(201)
    public AccountView register(@Body RegisterRequest request) {
        return AccountView.of(accounts.register(request.email(), request.password()));
    }

    @Post("/sign-in")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.TokenSignIn signIn(@Body SignInRequest request) {
        return accounts.signIn(request.email(), request.password());
    }

    /** Finishes a token sign-in for an account with a second factor. */
    @Post("/sign-in/second-factor")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.Tokens completeSignIn(@Body SecondFactorRequest request) {
        return accounts.completeSignIn(request.challenge(), request.method(), request.code());
    }

    /** Sends a sign-in code by email or SMS, for either kind of sign-in. */
    @Post("/sign-in/send-code")
    @Public
    @RateLimit(requests = 5, per = "PT15M", by = By.IP)
    public CodeSent sendSignInCode(@Body SendCodeRequest request) {
        return new CodeSent(accounts.sendSignInCode(request.challenge(), request.method()));
    }

    @Post("/refresh")
    @Public
    @RateLimit(requests = 30, per = "PT1M", by = By.IP)
    public Accounts.Tokens refresh(@Body RefreshRequest request) {
        return accounts.refresh(request.refreshToken());
    }

    @Post("/sign-out")
    @Public
    @Status(204)
    public void signOut(@Body RefreshRequest request) {
        accounts.signOut(request.refreshToken());
    }

    /** For browsers: signs in with a session cookie. Keep the returned csrfToken for requests that change things. */
    @Post("/session")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.SessionSignIn startSession(@Body SignInRequest request, Context ctx) {
        return accounts.signIn(ctx, request.email(), request.password());
    }

    /** Finishes a session sign-in for an account with a second factor. */
    @Post("/session/second-factor")
    @Public
    @RateLimit(requests = 10, per = "PT1M", by = By.IP)
    public Accounts.SessionStarted completeSession(@Body SecondFactorRequest request, Context ctx) {
        return accounts.completeSignIn(ctx, request.challenge(), request.method(), request.code());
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

    /** The session's CSRF token again, such as after a page reload. */
    @Get("/session")
    @Authenticated
    public SessionView session(Context ctx) {
        Session session = sessions.current(ctx).orElseThrow(() -> HttpStatusException.notFound(
            "This request isn't signed in with a session cookie. Sign in with POST /auth/session."));
        return new SessionView(session.csrfToken(), session.expiresAt());
    }

    /** Ends the session and deletes the cookie. Send the X-CSRF-Token header. */
    @Delete("/session")
    @Authenticated
    @Status(204)
    public void endSession(Context ctx) {
        sessions.end(ctx);
    }

    @Get("/me")
    @Authenticated
    public AccountView me(@CurrentUser Principal caller) {
        return AccountView.of(accounts.find(caller.subject()));
    }

    /** Changes the password and signs out every device. */
    @Post("/me/password")
    @Authenticated
    @RateLimit(requests = 5, per = "PT15M")
    @Status(204)
    public void changePassword(@CurrentUser Principal caller, @Body ChangePasswordRequest request) {
        accounts.changePassword(caller.subject(), request.currentPassword(), request.newPassword());
    }
}
