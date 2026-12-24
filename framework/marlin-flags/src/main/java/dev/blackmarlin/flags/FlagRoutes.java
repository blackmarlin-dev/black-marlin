package dev.blackmarlin.flags;

import dev.blackmarlin.core.inject.Container;
import java.util.Set;
import java.util.TreeSet;

/** The flags routes name with {@link Flag}, so {@link FlagsFeature} can check them as the app starts. */
final class FlagRoutes {

    private final Set<String> names = new TreeSet<>();
    private volatile Flags flags;

    static FlagRoutes of(Container container) {
        synchronized (container) {
            return container.find(FlagRoutes.class).orElseGet(() -> {
                FlagRoutes routes = new FlagRoutes();
                container.register(FlagRoutes.class, routes);
                return routes;
            });
        }
    }

    synchronized void add(String name) {
        names.add(name);
    }

    synchronized Set<String> names() {
        return Set.copyOf(names);
    }

    void connect(Flags flags) {
        this.flags = flags;
    }

    Flags flags() {
        Flags f = flags;
        if (f == null) {
            throw new IllegalStateException("A route uses @Flag, but the app has no Flags. Run `marlin add flags`, or provide one:"
                + " @Provides static Flags flags(Config config) { return Flags.builder(new InMemoryFlagStore()).fromConfig(config).build(); }");
        }
        return f;
    }
}
