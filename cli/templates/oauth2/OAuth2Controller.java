package {{basePkg}}.accounts;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.RateLimit;
import dev.blackmarlin.annotations.RateLimit.By;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.oauth2.OAuth2SignIn;
import dev.blackmarlin.validation.NotBlank;
import java.util.List;

/**
 * Sign-in with Google, GitHub, Microsoft, GitLab or any OIDC provider set under
 * marlin.oauth2.providers. Link a button to GET /auth/oauth2/{provider}:
 * <ul>
 *   <li>Pages on this API's site land on marlin.oauth2.redirect-to with the session cookie set.
 *   <li>Apps on another origin and mobile apps add {@code ?mode=code&return_to=<address>} (listed in
 *       marlin.oauth2.allowed-redirects) and land with {@code ?code=}; POST it to /auth/oauth2/token
 *       within a minute for tokens.
 *   <li>Accounts with a second factor land with {@code ?second_factor=<challenge>&methods=...}
 *       (or get the challenge from /auth/oauth2/token): finish at /auth/session/second-factor or
 *       /auth/sign-in/second-factor.
 *   <li>Failures land with {@code ?error=}: account_exists means the email has an account with a
 *       password. Sign in with it, then POST /auth/me/identities/{provider} and open the url it returns.
 * </ul>
 * Register {@code <marlin.oauth2.base-url>/auth/oauth2/<provider>/callback} as the redirect URI at
 * each provider. Added by `marlin add oauth2`.
 */
@Controller("/auth")
public class OAuth2Controller {

    public record Providers(List<String> providers) {
    }

    public record ExchangeRequest(@NotBlank String code) {
    }

    /** Open url in the browser within five minutes to link the provider. */
    public record LinkStart(String url) {
    }

    private final OAuth2SignIn signIn;

    public OAuth2Controller(OAuth2SignIn signIn) {
        this.signIn = signIn;
    }

    /** The providers to show buttons for. */
    @Get("/oauth2")
    @Public
    public Providers providers() {
        return new Providers(signIn.providers());
    }

    @Get("/oauth2/{provider}")
    @Public
    @RateLimit(requests = 30, per = "PT1M", by = By.IP)
    @Status(302)
    public void start(@Param String provider, Context ctx) {
        ctx.redirect(signIn.start(ctx, provider));
    }

    @Get("/oauth2/{provider}/callback")
    @Public
    @Status(302)
    public void callback(@Param String provider, Context ctx) {
        ctx.redirect(signIn.callback(ctx, provider));
    }

    /** Tokens for the one-time code of mode=code, or a second-factor challenge. */
    @Post("/oauth2/token")
    @Public
    @RateLimit(requests = 30, per = "PT1M", by = By.IP)
    public Accounts.TokenSignIn exchange(@Body ExchangeRequest request) {
        return signIn.exchange(request.code());
    }

    @Get("/me/identities")
    @Authenticated
    public List<OAuth2SignIn.Linked> identities(@CurrentUser Principal caller) {
        return signIn.identities(caller.subject());
    }

    /** An address that links the provider to the signed-in account; return_to is where to land after. */
    @Post("/me/identities/{provider}")
    @Authenticated
    public LinkStart link(@CurrentUser Principal caller, @Param String provider, @Query("return_to") String returnTo) {
        return new LinkStart(signIn.linkUrl(caller.subject(), provider, returnTo));
    }

    /** Refused while it's the only way into an account without a password. */
    @Delete("/me/identities/{provider}")
    @Authenticated
    @Status(204)
    public void unlink(@CurrentUser Principal caller, @Param String provider) {
        signIn.unlink(caller.subject(), provider);
    }
}
