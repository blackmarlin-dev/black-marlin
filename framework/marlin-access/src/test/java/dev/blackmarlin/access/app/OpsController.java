package dev.blackmarlin.access.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Permission;
import dev.blackmarlin.annotations.PermissionGroup;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.RoleGroup;
import dev.blackmarlin.annotations.Roles;

@Controller
public class OpsController {

    @Get("/reports")
    @Roles("ANALYST")
    public String reports() {
        return "ok";
    }

    @Post("/refunds")
    @Permission("orders:refund")
    public void refund() {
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
