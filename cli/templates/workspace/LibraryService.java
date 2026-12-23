package {{basePkg}};

import dev.blackmarlin.annotations.Injectable;

/** Exported by {{Name}}Module, so the apps that import it can inject it. */
@Injectable
public class {{Name}}Service {

    public String describe() {
        return "{{name}}";
    }
}
