package dev.blackmarlin.accounts.app;

import dev.blackmarlin.accounts.IssuedApiKeys;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.validation.NotBlank;
import java.util.Map;
import java.util.Set;

/** Admins issue keys for services; services call /reports with them. */
@Controller
public class ApiKeysController {

    public record IssueKey(@NotBlank String name, @NotBlank String service) {
    }

    private final IssuedApiKeys keys;

    public ApiKeysController(IssuedApiKeys keys) {
        this.keys = keys;
    }

    @Post("/api-keys")
    @Roles("ADMIN")
    @Status(201)
    public Map<String, String> issue(@Body IssueKey request) {
        IssuedApiKeys.Issued issued = keys.issue(request.name(),
            new Principal("service:" + request.service(), Set.of("SERVICE"), Set.of(), Map.of()), null);
        return Map.of("id", issued.id(), "key", issued.key());
    }

    @Delete("/api-keys/{id}")
    @Roles("ADMIN")
    @Status(204)
    public void revoke(@Param String id) {
        if (!keys.revoke(id)) {
            throw HttpStatusException.notFound("No active API key " + id + ".");
        }
    }

    @Get("/reports")
    @Roles("SERVICE")
    public String reports(@CurrentUser Principal caller) {
        return "reports for " + caller.subject();
    }
}
