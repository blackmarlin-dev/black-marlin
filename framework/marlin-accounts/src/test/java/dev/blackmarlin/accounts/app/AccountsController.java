package dev.blackmarlin.accounts.app;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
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

@Controller("/auth")
public class AccountsController {

    // Accounts checks the email and the password length (marlin.accounts.min-password-length), so both errors come back together.
    public record RegisterRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 256) String password) {
    }

    public record SignInRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
    }

    public record AccountView(String id, String email, Set<String> roles, Instant createdAt) {
        static AccountView of(Account a) {
            return new AccountView(a.id(), a.email(), a.roles(), a.createdAt());
        }
    }

    /** What a session sign-in returns; the cookie itself is HttpOnly, out of JavaScript's reach. */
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
    @Status(201)
    public AccountView register(@Body RegisterRequest request) {
        return AccountView.of(accounts.register(request.email(), request.password()));
    }

    @Post("/sign-in")
    @Public
    public Accounts.Tokens signIn(@Body SignInRequest request) {
        return accounts.signIn(request.email(), request.password());
    }

    @Post("/refresh")
    @Public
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
    public SessionView startSession(@Body SignInRequest request, Context ctx) {
        Sessions.Started started = accounts.signIn(ctx, request.email(), request.password());
        return new SessionView(started.csrfToken(), started.expiresAt());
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

    @Post("/me/password")
    @Authenticated
    @Status(204)
    public void changePassword(@CurrentUser Principal caller, @Body ChangePasswordRequest request) {
        accounts.changePassword(caller.subject(), request.currentPassword(), request.newPassword());
    }
}
