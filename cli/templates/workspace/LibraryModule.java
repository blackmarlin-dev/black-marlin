package {{basePkg}};

import dev.blackmarlin.annotations.Module;

/**
 * The {{name}} library's module. Apps import it with {@code @Module(imports = {{Name}}Module.class)}
 * and can inject what it exports.
 */
@Module(providers = {{Name}}Service.class, exports = {{Name}}Service.class)
public final class {{Name}}Module {
}
