package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Slice;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Run;
import dev.blackmarlin.tests.data.app.Runs;
import dev.blackmarlin.tests.data.app.Ticket;
import dev.blackmarlin.tests.data.app.Ticket.Priority;
import dev.blackmarlin.tests.data.app.Ticket.State;
import dev.blackmarlin.tests.data.app.Ticket_;
import dev.blackmarlin.tests.data.app.Ticket_Priority_Stored;
import dev.blackmarlin.tests.data.app.Ticket_State_Stored;
import dev.blackmarlin.tests.data.app.Tickets;
import dev.blackmarlin.tests.data.app.shared.RunState;
import dev.blackmarlin.tests.data.app.shared.RunState_Stored;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @Stored enums are written and read as their codes, in every generated query. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class StoredEnumsTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from tickets");
        db.update("delete from runs");
    }

    private static List<String> titles(List<Ticket> tickets) {
        return tickets.stream().map(Ticket::title).toList();
    }

    @Test
    void rowsHoldTheCodes(Tickets tickets, Db db) {
        Ticket saved = tickets.insert(Ticket.of("a", State.WAITING, Priority.URGENT));
        assertEquals("W 3", db.queryOne("select state || ' ' || priority from tickets",
            row -> row.getString(1)).orElseThrow());
        assertEquals(saved, tickets.getById(saved.id()));

        Ticket closed = tickets.update(new Ticket(saved.id(), "a", State.CLOSED, Priority.LOW));
        assertEquals(closed, tickets.getById(saved.id()));
        assertEquals("C 1", db.queryOne("select state || ' ' || priority from tickets",
            row -> row.getString(1)).orElseThrow());
    }

    @Test
    void derivedAndWrittenQueriesSendCodes(Tickets tickets) {
        tickets.insertAll(List.of(
            Ticket.of("a", State.OPEN, Priority.LOW),
            Ticket.of("b", State.OPEN, Priority.URGENT),
            Ticket.of("c", State.WAITING, Priority.NORMAL),
            Ticket.of("d", State.CLOSED, Priority.URGENT)));

        assertEquals(List.of("a", "b"), titles(tickets.findByStateOrderByTitle(State.OPEN)));
        assertEquals(List.of("a", "b", "c"), titles(tickets.findByStateInOrderByTitle(Set.of(State.OPEN, State.WAITING))));
        assertEquals(List.of(), tickets.findByStateInOrderByTitle(List.of()));
        assertEquals(2, tickets.countByPriority(Priority.URGENT));
        assertEquals(List.of("b"), titles(tickets.atLeast(State.OPEN, Priority.NORMAL)), "numbers compare as numbers");
    }

    @Test
    void selectsSendCodes(Tickets tickets) {
        tickets.insertAll(List.of(
            Ticket.of("a", State.OPEN, Priority.LOW),
            Ticket.of("b", State.CLOSED, Priority.URGENT),
            Ticket.of("c", State.WAITING, Priority.NORMAL)));

        assertEquals(List.of("b"), titles(tickets.select().where(Ticket_.state.eq(State.CLOSED)).list()));
        assertEquals(List.of("a", "c"), titles(tickets.select().where(Ticket_.state.ne(State.CLOSED))
            .orderBy(Ticket_.title.asc()).list()));
        assertEquals(List.of("a", "c"), titles(tickets.select().where(Ticket_.priority.lt(Priority.URGENT))
            .orderBy(Ticket_.title.asc()).list()));
        assertEquals(List.of("b", "c"), titles(tickets.select().where(Ticket_.state.in(List.of(State.CLOSED, State.WAITING)))
            .orderBy(Ticket_.title.asc()).list()));
        assertEquals(List.of("c", "b"), titles(tickets.select()
            .where(Ticket_.priority.between(Priority.NORMAL, Priority.URGENT)).orderBy(Ticket_.priority.asc()).list()));
    }

    @Test
    void cursorsCarryCodes(Tickets tickets) {
        List<Ticket> all = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            all.add(Ticket.of("t" + i, State.values()[i % 3], Priority.values()[i / 3]));
        }
        tickets.insertAll(all);

        List<Ticket> expected = tickets.select().orderBy(Ticket_.state.asc(), Ticket_.priority.desc()).list();
        List<Ticket> walked = new ArrayList<>();
        String cursor = null;
        do {
            Slice<Ticket> slice = tickets.select().orderBy(Ticket_.state.asc(), Ticket_.priority.desc()).slice(2, cursor);
            walked.addAll(slice.items());
            cursor = slice.next();
        } while (cursor != null);
        assertEquals(titles(expected), titles(walked));
        assertEquals("C", Ticket_State_Stored.code(walked.getFirst().state()), "ordered by the stored code");
    }

    @Test
    void handWrittenQueriesUseTheMapping(Tickets tickets, Db db) {
        tickets.insert(Ticket.of("a", State.OPEN, Priority.NORMAL));
        List<State> read = db.query("select state from tickets where priority = ?",
            row -> Ticket_State_Stored.read(row, 1), Ticket_Priority_Stored.code(Priority.NORMAL));
        assertEquals(List.of(State.OPEN), read);
        assertEquals(Priority.URGENT, Ticket_Priority_Stored.of(3));
    }

    @Test
    void anUnknownCodeNamesTheColumn(Tickets tickets, Db db) {
        db.update("alter table tickets drop constraint tickets_state_check");
        try {
            db.update("insert into tickets (id, title, state, priority) values (gen_random_uuid(), 'x', 'Z', 1)");
            DataException e = assertThrows(DataException.class, tickets::findAll);
            assertTrue(e.getMessage().contains("state") && e.getMessage().contains("Z"), e.getMessage());
        } finally {
            db.update("delete from tickets");
            db.update("alter table tickets add constraint tickets_state_check check (state in ('O', 'W', 'C'))");
        }
    }

    @Test
    void anEnumWithoutMarlinIsStoredByItsLowercaseNames(Runs runs, Db db) {
        Run waiting = runs.insert(new Run(null, "review", RunState.WAITING_HUMAN));
        runs.insert(new Run(null, "build", RunState.SUCCEEDED));
        assertEquals("waiting_human", db.queryOne("select state from runs where name = 'review'",
            row -> row.getString(1)).orElseThrow(), "the check constraint allows only lowercase names");
        assertEquals(waiting, runs.getById(waiting.id()));
        assertEquals(List.of("review"), runs.findByStateIn(List.of(RunState.WAITING_HUMAN, RunState.PENDING)).stream()
            .map(Run::name).toList());
        assertEquals(1L, db.queryOne("select count(*) from runs where state = ?",
            row -> row.getLong(1), RunState_Stored.code(RunState.SUCCEEDED)).orElseThrow());
    }
}
