package {{pkg}};

import dev.blackmarlin.annotations.Module;

@Module(
    imports = {{dbModule}}.class,
    controllers = {{Plural}}Controller.class,
    providers = {{{Plural}}Service.class, {{Plural}}Repository.class},
    exports = {{Plural}}Service.class
)
public final class {{Plural}}Module {
}
