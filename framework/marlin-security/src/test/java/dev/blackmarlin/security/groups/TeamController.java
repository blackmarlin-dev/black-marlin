package dev.blackmarlin.security.groups;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.PermissionGroup;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.RoleGroup;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;

@Controller("/team")
public class TeamController {

    @Get("/deploys")
    @RoleGroup(Groups.ENGINEERING)
    public List<String> deploys(@CurrentUser Principal caller) {
        return caller.roles().stream().sorted().toList();
    }

    @Post("/pages")
    @RoleGroup(Groups.ON_CALL)
    public void page() {
    }

    @Post("/posts")
    @PermissionGroup(Groups.EDITOR)
    public void publish() {
    }
}
