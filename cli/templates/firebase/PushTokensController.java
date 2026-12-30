package {{pkg}};

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Pattern;
import dev.blackmarlin.validation.Size;
import java.time.Instant;

/**
 * The devices the caller receives push messages on: the client registers the token FCM's
 * getToken() gives it after sign-in, and removes it at sign-out. Added by `marlin add firebase`.
 */
@Authenticated
@Controller("/me/push-tokens")
public class PushTokensController {

    public record NewPushToken(
        @NotBlank @Size(max = 512) String token,
        @Pattern(regexp = "android|ios|web") String platform) {
    }

    private final Push push;

    public PushTokensController(Push push) {
        this.push = push;
    }

    @Post
    @Status(204)
    public void register(@CurrentUser Principal caller, @Body NewPushToken body) {
        push.tokens().register(caller.subject(), body.token(), body.platform(), Instant.now());
    }

    @Delete
    @Status(204)
    public void remove(@CurrentUser Principal caller, @Query String token) {
        if (!push.tokens().remove(caller.subject(), token)) {
            throw HttpStatusException.notFound("You have no such push token. Register it with POST /me/push-tokens.");
        }
    }
}
