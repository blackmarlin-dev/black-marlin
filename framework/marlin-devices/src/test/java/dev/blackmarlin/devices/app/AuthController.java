package dev.blackmarlin.devices.app;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;

/** Sign-in as `marlin add accounts` generates it, cut down to what the device tests use. */
@Controller("/auth")
public class AuthController {

    public record Credentials(String email, String password) {
    }

    public record SecondFactor(String challenge, String method, String code) {
    }

    public record Refresh(String refreshToken) {
    }

    public record Registered(String id) {
    }

    private final Accounts accounts;

    public AuthController(Accounts accounts) {
        this.accounts = accounts;
    }

    @Public
    @Post("/register")
    public Registered register(@Body Credentials request) {
        return new Registered(accounts.register(request.email(), request.password()).id());
    }

    @Public
    @Post("/sign-in")
    public Accounts.TokenSignIn signIn(@Body Credentials request) {
        return accounts.signIn(request.email(), request.password());
    }

    @Public
    @Post("/sign-in/send-code")
    public void sendCode(@Body SecondFactor request) {
        accounts.sendSignInCode(request.challenge(), request.method());
    }

    @Public
    @Post("/sign-in/second-factor")
    public Accounts.Tokens complete(@Body SecondFactor request) {
        return accounts.completeSignIn(request.challenge(), request.method(), request.code());
    }

    @Public
    @Post("/refresh")
    public Accounts.Tokens refresh(@Body Refresh request) {
        return accounts.refresh(request.refreshToken());
    }

    @Authenticated
    @Post("/email-codes")
    public List<String> emailCodes(@CurrentUser Principal caller) {
        return accounts.mfa().enableEmailCodes(caller.subject());
    }
}
