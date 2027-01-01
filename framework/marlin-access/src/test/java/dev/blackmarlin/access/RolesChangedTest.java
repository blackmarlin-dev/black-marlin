package dev.blackmarlin.access;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.data.Db;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** RolesChanged listeners hear each grant and revoke, with the roles the subject has then. */
class RolesChangedTest {

    private static Db database() throws Exception {
        Db db = Db.builder().url("jdbc:h2:mem:roles-changed-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = DatabaseAccessSource.class.getResourceAsStream("marlin_access.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        }
        return db;
    }

    @Test
    void listenersHearTheRolesAfterEachChangeAndAFailingOneDoesntUndoIt() throws Exception {
        List<String> heard = new ArrayList<>();
        DatabaseAccessSource access = DatabaseAccessSource.builder(database()).syncNames(false)
            .names(new AccessNames(Set.of(), Set.of(), Map.of()))
            .onRolesChanged((subject, roles) -> {
                throw new IllegalStateException("the other system is down");
            })
            .onRolesChanged((subject, roles) -> heard.add(subject + " " + roles))
            .build();

        access.admin().grantRole("ada", "SUPPORT");
        access.admin().grantRole("ada", "ADMIN");
        access.admin().revokeRole("ada", "SUPPORT");

        assertEquals(List.of("ada [SUPPORT]", "ada [ADMIN, SUPPORT]", "ada [ADMIN]"), heard);
        assertEquals(Set.of("ADMIN"), access.resolve(Principal.of("ada")).roles(), "the failing listener undid nothing");
    }
}
