package {{pkg}};

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;

@Controller("/{{path}}")
public class {{Name}}Controller {

    @Get
    public String hello() {
        return "{{Name}} works";
    }
}
