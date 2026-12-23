package dev.blackmarlin.modules;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Style;
import java.util.HashSet;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * The NestJS style: starts an app from a root {@code @Module}. Generated wiring is found with
 * {@link ServiceLoader}; imported modules, and the {@code @Global} modules whose exports a module
 * uses, are wired before it, and each module is wired once.
 */
public final class ModulesStyle implements Style {

    @Override
    public String name() {
        return "modules";
    }

    @Override
    public boolean supports(Class<?> root) {
        return find(root).isPresent();
    }

    @Override
    public void configure(Class<?> root, MarlinApp app) {
        ModuleWiring wiring = find(root).orElseThrow();
        wire(wiring, app, new HashSet<>());
    }

    private static void wire(ModuleWiring wiring, MarlinApp app, Set<Class<?>> done) {
        if (!done.add(wiring.moduleType())) {
            return;
        }
        for (ModuleWiring global : wiring.globals()) {
            wire(global, app, done);
        }
        for (ModuleWiring imported : wiring.imports()) {
            wire(imported, app, done);
        }
        wiring.wire(app.container(), app);
    }

    static Optional<ModuleWiring> find(Class<?> root) {
        return ServiceLoader.load(ModuleWiring.class, root.getClassLoader()).stream()
            .map(ServiceLoader.Provider::get)
            .filter(w -> w.moduleType() == root)
            .findFirst();
    }
}
