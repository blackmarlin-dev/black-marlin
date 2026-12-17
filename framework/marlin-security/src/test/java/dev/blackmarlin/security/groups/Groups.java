package dev.blackmarlin.security.groups;

import dev.blackmarlin.annotations.PermissionGroup;
import dev.blackmarlin.annotations.RoleGroup;

public final class Groups {

    @RoleGroup.Members({"BACKEND", "FRONTEND"})
    public static final String ENGINEERING = "ENGINEERING";

    @RoleGroup.Stored
    public static final String ON_CALL = "ON_CALL";

    @PermissionGroup.Members({"posts:write", "posts:publish"})
    public static final String EDITOR = "EDITOR";

    private Groups() {
    }
}
