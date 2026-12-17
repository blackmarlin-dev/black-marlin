package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;
import java.time.Instant;
import java.util.Set;

/**
 * Register, sign in, refresh and sign out. Send the access token as {@code Authorization: Bearer};
 * when it expires, post the refresh token to /auth/refresh for a new pair. Added by
 * `marlin add accounts`.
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

    /** What callers see of an account: never the password hash. */
    public record AccountView(String id, String email, Set<String> roles, Instant createdAt) {

        static AccountView of(Account account) {
            return new AccountView(account.id(), account.email(), account.roles(), account.createdAt());
        }
    }

    private final Accounts accounts;

    public AccountsController(Accounts accounts) {
        this.accounts = accounts;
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

    @Get("/me")
    @Authenticated
    public AccountView me(@CurrentUser Principal caller) {
        return AccountView.of(accounts.find(caller.subject()));
    }

    /** Changes the password and signs out every device. */
    @Post("/me/password")
    @Authenticated
    @Status(204)
    public void changePassword(@CurrentUser Principal caller, @Body ChangePasswordRequest request) {
        accounts.changePassword(caller.subject(), request.currentPassword(), request.newPassword());
    }
}
