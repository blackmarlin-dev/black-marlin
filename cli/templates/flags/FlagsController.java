package {{pkg}};

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.flags.FlagRule;
import dev.blackmarlin.flags.Flags;
import java.util.List;
import java.util.Map;

/**
 * The caller's flags for clients, and the rules for admins: change @Roles to whoever manages flags in your
 * app. Added by `marlin add flags`.
 */
@Controller("/flags")
public class FlagsController {

    private final Flags flags;

    public FlagsController(Flags flags) {
        this.flags = flags;
    }

    /** The caller's flags, on or off: api.flags.current() in the TypeScript client. Never the rules. */
    @Public
    @Get
    public Map<String, Boolean> current() {
        return flags.evaluated();
    }

    /** Every flag's rule, and where it's set. */
    @Roles("admin")
    @Get("/rules")
    public List<FlagRule> rules() {
        return flags.rules();
    }

    /** Adds or changes a flag in the database; flags in configuration are fixed. */
    @Roles("admin")
    @Put("/{name}")
    public FlagRule set(@Param String name, @Body FlagRule.Change change) {
        return flags.set(name, change);
    }

    @Roles("admin")
    @Delete("/{name}")
    @Status(204)
    public void remove(@Param String name) {
        if (!flags.remove(name)) {
            throw HttpStatusException.notFound("There's no flag " + name + " in the database.");
        }
    }
}
