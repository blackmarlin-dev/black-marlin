package {{pkg}};

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;

// Who may call these routes: @Public, @Authenticated, @Roles(...) or @Permission(...).
{{access}}
@Controller("/{{path}}")
public class {{Name}}Controller {

    @Get
    public String hello() {
        return "{{Name}} works";
    }
}
