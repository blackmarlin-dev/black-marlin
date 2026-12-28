package dev.blackmarlin.security.tokens;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;

@Controller
public class TokensController {

    @Get("/me")
    @Authenticated
    public String me(@CurrentUser Principal caller) {
        return caller.subject() + " " + caller.roles().stream().sorted().toList();
    }

    @Get("/me/permissions")
    @Authenticated
    public String permissions(@CurrentUser Principal caller) {
        return caller.permissions().stream().sorted().toList().toString();
    }
}
