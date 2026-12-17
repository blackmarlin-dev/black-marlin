package dev.blackmarlin.access.app;

import dev.blackmarlin.annotations.PermissionGroup;
import dev.blackmarlin.annotations.RoleGroup;

public final class Groups {

    @RoleGroup.Stored
    public static final String ON_CALL = "ON_CALL";

    @PermissionGroup.Members({"posts:write", "posts:publish"})
    public static final String EDITOR = "EDITOR";

    private Groups() {
    }
}
