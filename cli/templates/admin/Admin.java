package {{pkg}};

import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.annotations.Roles;
{{entityImport}}
/**
 * The admin screen for {{Entity}} rows, at /admin once marlin.admin.enabled is true. list picks
 * the columns and search the text columns the search box looks in; the build checks each name
 * against {{Entity}}. @Encrypt values always show as ******, @Mask values as masked.
 */
@Admin(entity = {{Entity}}.class,{{lists}})
@Roles("admin")
public class {{Entity}}Admin {
}
