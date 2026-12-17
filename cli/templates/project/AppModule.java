package {{basePkg}};

import {{basePkg}}.hello.HelloModule;
import dev.blackmarlin.annotations.Module;

/** The root module. `marlin generate module` adds new modules to its imports. */
@Module(imports = HelloModule.class)
public final class AppModule {
}
