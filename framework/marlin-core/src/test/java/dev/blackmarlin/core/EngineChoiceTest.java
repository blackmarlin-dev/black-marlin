package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.core.spi.Engine;
import dev.blackmarlin.core.spi.RequestDispatcher;
import dev.blackmarlin.core.spi.RunningServer;
import dev.blackmarlin.core.spi.ServerOptions;
import java.util.List;
import org.junit.jupiter.api.Test;

/** How marlin.server.engine picks an engine, and what it says when it can't. */
class EngineChoiceTest {

    record Named(String name, int priority) implements Engine {
        @Override
        public RunningServer start(ServerOptions options, RequestDispatcher dispatcher) {
            throw new UnsupportedOperationException();
        }
    }

    private static final List<Engine> HELIDON_ONLY = List.of(new Named("helidon", 10));

    @Test
    void withoutASettingTheHighestPriorityEngineIsUsed() {
        assertEquals("helidon", MarlinApp.engine("", List.of(new Named("jdk", 0), new Named("helidon", 10))).name());
    }

    @Test
    void aMarlinEngineThatIsMissingIsToldWhichModuleToAdd() {
        var e = assertThrows(IllegalStateException.class, () -> MarlinApp.engine("jdk", HELIDON_ONLY));
        assertEquals("marlin.server.engine is 'jdk', but that engine isn't on the classpath. Available: helidon. Add"
            + " dev.blackmarlin:marlin-server-jdk or change the setting.", e.getMessage());
    }

    @Test
    void aNameThatIsNoEngineIsNotToldToAddAModuleThatDoesNotExist() {
        var e = assertThrows(IllegalStateException.class, () -> MarlinApp.engine("netty", HELIDON_ONLY));
        assertEquals("marlin.server.engine is 'netty', which isn't an HTTP engine. Black Marlin's engines are helidon and"
            + " jdk; on the classpath: helidon. Set it to one of those, or remove it to use helidon.", e.getMessage());
    }
}
