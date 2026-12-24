package dev.blackmarlin.webhooks.app;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.webhooks.VerifyWebhook;
import java.util.Map;

/** Routes that receive other services' webhooks, one per scheme. */
@Public
@Controller("/incoming")
public class IncomingController {

    /** The fields the tests send. */
    public record Event(String id, String type, String action, String event, Boolean fail, Boolean ok) {
    }

    private final Handled handled;

    public IncomingController(Handled handled) {
        this.handled = handled;
    }

    @Post("/standard")
    @VerifyWebhook("standard")
    public Map<String, Object> standard(@Body Event event) {
        return handled.add("standard", event);
    }

    @Post("/stripe")
    @VerifyWebhook("stripe")
    public Map<String, Object> stripe(@Body Event event) {
        return handled.add("stripe", event);
    }

    @Post("/github")
    @VerifyWebhook("github")
    public Map<String, Object> github(@Body Event event) {
        return handled.add("github", event);
    }

    @Post("/paystack")
    @VerifyWebhook("paystack")
    public Map<String, Object> paystack(@Body Event event) {
        return handled.add("paystack", event);
    }

    @Post("/partner")
    @VerifyWebhook("partner")
    public Map<String, Object> partner(@Body Event event) {
        if (Boolean.TRUE.equals(event.fail())) {
            throw new IllegalStateException("the handler failed");
        }
        return handled.add("partner", event);
    }
}
