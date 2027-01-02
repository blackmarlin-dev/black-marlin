package dev.blackmarlin.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.admin.app.AppModule;
import dev.blackmarlin.admin.app.Refund;
import dev.blackmarlin.admin.app.Refunds;
import dev.blackmarlin.admin.app.Ticket;
import dev.blackmarlin.admin.app.Tickets;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The admin screens `marlin g admin` describes, on Postgres in Docker. */
class AdminTest {

    private static final int TICKETS = 24;
    private static TestApp app;
    private static UUID first;

    private static final TestUser ADMIN = TestUser.of("grace").roles("admin").claim("tenant", "harbour");
    private static final TestUser SUPPORT = TestUser.of("ada").roles("support").claim("tenant", "harbour");
    private static final TestUser PII = TestUser.of("alan").roles("support").permissions("customers.read-pii")
        .claim("tenant", "harbour");
    private static final TestUser OTHER_TENANT = TestUser.of("edsger").roles("support").claim("tenant", "quay");
    private static final TestUser CUSTOMER = TestUser.of("linus").claim("tenant", "harbour");

    @BeforeAll
    static void start() throws Exception {
        app = TestApp.start(AppModule.class);
        Tickets tickets = app.get(Tickets.class);
        Tenants tenants = app.get(Tenants.class);
        List<Ticket> harbour = new ArrayList<>();
        for (int i = 0; i < TICKETS; i++) {
            Ticket.Status status = Ticket.Status.values()[i % 3];
            harbour.add(new Ticket(UUID.randomUUID(), "HS-" + (1001 + i), "customer" + i + "@harbour.example", status,
                i % 4 == 0, new BigDecimal(10 + i + ".50"), "Called back on " + (i + 1) + " May", null, null));
        }
        first = harbour.getFirst().id();
        tenants.runAs("harbour", () -> tickets.insertAll(harbour));
        tenants.runAs("quay", () -> tickets.insert(new Ticket(UUID.randomUUID(), "QY-2001", "dock@quay.example",
            Ticket.Status.OPEN, true, new BigDecimal("99.00"), null, null, null)));
        app.get(Refunds.class).insert(new Refund(null, "Damaged in transit", null));
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static Map<String, Object> list(TestUser user, String query) {
        TestResponse response = app.client().as(user).get("/admin/api/tickets" + query);
        assertEquals(200, response.status(), response.body());
        return json(response);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(TestResponse response) {
        return (Map<String, Object>) response.json();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> listing) {
        return (List<Map<String, Object>>) listing.get("rows");
    }

    @SuppressWarnings("unchecked")
    private static List<String> cells(Map<String, Object> row) {
        return (List<String>) row.get("cells");
    }

    @Test
    void theIndexShowsTheScreensTheCallerMayOpen() {
        Map<String, Object> admin = json(app.client().as(ADMIN).get("/admin/api"));
        assertEquals("Harbour Supply", admin.get("title"));
        assertEquals("grace", admin.get("user"));
        assertEquals(List.of(Map.of("name", "tickets", "label", "Tickets"), Map.of("name", "refunds", "label", "Refunds"),
            Map.of("name", "flagged-reviews", "label", "Flagged reviews")), admin.get("screens"));
        assertEquals(List.of(Map.of("name", "tickets", "label", "Tickets")),
            json(app.client().as(SUPPORT).get("/admin/api")).get("screens"));
        assertEquals(List.of(), json(app.client().as(CUSTOMER).get("/admin/api")).get("screens"));
        assertEquals(401, app.client().anonymous().get("/admin/api").status());
    }

    @Test
    void eachScreenChecksItsOwnRule() {
        assertEquals(403, app.client().as(SUPPORT).get("/admin/api/refunds").status());
        assertEquals(403, app.client().as(CUSTOMER).get("/admin/api/tickets").status());
        assertEquals(401, app.client().anonymous().get("/admin/api/tickets").status());
        assertEquals(401, app.client().anonymous().get("/admin/api/tickets/" + first).status());
        TestResponse refunds = app.client().as(ADMIN).get("/admin/api/refunds");
        assertEquals(200, refunds.status(), refunds.body());
        assertEquals("Damaged in transit", cells(rows(json(refunds)).getFirst()).get(1));
    }

    @Test
    void aSectionListsRowsFromCodeWithItsPresetFilter() {
        assertEquals(403, app.client().as(SUPPORT).get("/admin/api/flagged-reviews").status());
        Map<String, Object> page = json(app.client().as(ADMIN).get("/admin/api/flagged-reviews?size=3"));
        assertEquals("Flagged reviews", page.get("label"));
        assertEquals(List.of(Map.of("name", "status", "label", "Status", "options", List.of("open", "closed"), "preset", "open")),
            page.get("filters"));
        assertEquals(List.of("r1", "r2", "r3"), rows(page).stream().map(r -> r.get("id")).toList());
        assertEquals(List.of("customer1", "Review 1 says\nsomething rude"), cells(rows(page).getFirst()));
        assertEquals("r3", page.get("next"));
        Map<String, Object> next = json(app.client().as(ADMIN).get("/admin/api/flagged-reviews?size=3&after=r3"));
        assertEquals(List.of("r4", "r5", "r6"), rows(next).stream().map(r -> r.get("id")).toList());

        TestResponse bad = app.client().as(ADMIN).get("/admin/api/flagged-reviews?status=spam");
        assertEquals(400, bad.status());
        assertTrue(bad.body().contains("Filter 'status' can't be 'spam'. Use one of: open, closed."), bad.body());
        TestResponse big = app.client().as(ADMIN).get("/admin/api/flagged-reviews?size=500");
        assertEquals(400, big.status());
        assertTrue(big.body().contains("size is a number of rows, 1 to 200, not '500'."), big.body());
        TestResponse search = app.client().as(ADMIN).get("/admin/api/flagged-reviews?q=rude");
        assertEquals(400, search.status());
        assertTrue(search.body().contains("Flagged reviews has no search. Leave out ?q=."), search.body());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSectionsActionsNeedTheirReasonAndCloseTheRow() {
        assertEquals(404, app.client().as(ADMIN).get("/admin/api/flagged-reviews/r99").status());
        Map<String, Object> review = json(app.client().as(ADMIN).get("/admin/api/flagged-reviews/r7"));
        assertEquals("Review by customer7", review.get("title"));
        assertEquals(List.of(Map.of("name", "keep", "label", "Keep", "destructive", false, "reason", false),
            Map.of("name", "remove", "label", "Remove review", "destructive", true, "reason", true)), review.get("actions"));

        assertEquals(403, app.client().as(SUPPORT).post("/admin/api/flagged-reviews/r7/remove", Map.of("reason", "x")).status());
        TestResponse noReason = app.client().as(ADMIN).post("/admin/api/flagged-reviews/r7/remove", Map.of("reason", "  "));
        assertEquals(400, noReason.status());
        assertTrue(noReason.body().contains("Remove review needs a reason. Send {\\\"reason\\\": \\\"...\\\"} saying why."),
            noReason.body());
        TestResponse unknown = app.client().as(ADMIN).post("/admin/api/flagged-reviews/r7/ban", Map.of());
        assertEquals(409, unknown.status());
        assertTrue(unknown.body().contains("Review by customer7 can't be 'ban' now. It offers: keep, remove."), unknown.body());

        TestResponse removed = app.client().as(ADMIN).post("/admin/api/flagged-reviews/r7/remove", Map.of("reason", "Abuse"));
        assertEquals(200, removed.status(), removed.body());
        Map<String, Object> after = json(removed);
        assertEquals(List.of(), after.get("actions"));
        List<Map<String, Object>> values = (List<Map<String, Object>>) after.get("values");
        assertEquals("removed", values.get(1).get("value"));
        assertEquals("grace: Abuse", values.get(2).get("value"));
        assertEquals(List.of("r7"), rows(json(app.client().as(ADMIN).get("/admin/api/flagged-reviews?status=closed")))
            .stream().map(r -> r.get("id")).toList());

        TestResponse again = app.client().as(ADMIN).post("/admin/api/flagged-reviews/r7/keep", null);
        assertEquals(409, again.status());
        assertTrue(again.body().contains("Review by customer7 can't be 'keep' now. Nothing is left to do to it."), again.body());
    }

    @Test
    void theListShowsTheChosenColumnsNewestFirstWithEmailsMasked() {
        Map<String, Object> listing = list(SUPPORT, "");
        assertEquals("Tickets", listing.get("label"));
        assertEquals(List.of("number", "email", "status", "urgent", "total", "createdAt"),
            ((List<?>) listing.get("columns")).stream().map(c -> ((Map<?, ?>) c).get("name")).toList());
        assertEquals("createdAt", listing.get("sort"));
        assertEquals("desc", listing.get("dir"));
        assertEquals(true, listing.get("searchable"));
        assertEquals(List.of("status", "urgent"),
            ((List<?>) listing.get("filters")).stream().map(f -> ((Map<?, ?>) f).get("name")).toList());
        List<Map<String, Object>> rows = rows(listing);
        assertEquals(TICKETS, rows.size());
        List<String> top = cells(rows.getFirst());
        assertTrue(top.get(1).matches("c\\*+@harbour\\.example"), top.toString());

        List<String> unmasked = cells(rows(list(PII, "?q=HS-1001")).getFirst());
        assertEquals(List.of("HS-1001", "customer0@harbour.example", "OPEN", "true", "10.50"), unmasked.subList(0, 5));
    }

    @Test
    void searchMatchesAnyTextColumnIgnoringCase() {
        assertEquals(List.of("HS-1012"), numbers(list(SUPPORT, "?q=hs-1012")));
        assertEquals(List.of("HS-1008"), numbers(list(SUPPORT, "?q=CUSTOMER7%40")));
        assertEquals(List.of(), numbers(list(SUPPORT, "?q=%25")), "a % is taken literally");
    }

    @Test
    void filtersNarrowTheListAndABadValueNamesTheChoices() {
        List<Map<String, Object>> open = rows(list(SUPPORT, "?status=OPEN&urgent=true"));
        assertEquals(TICKETS / 12, open.size());
        open.forEach(row -> assertEquals(List.of("OPEN", "true"), cells(row).subList(2, 4)));
        TestResponse bad = app.client().as(SUPPORT).get("/admin/api/tickets?status=SHUT");
        assertEquals(400, bad.status());
        assertTrue(bad.body().contains("Filter 'status' can't be 'SHUT'. Use one of: OPEN, WAITING, CLOSED."), bad.body());
    }

    @Test
    void sortingIsByColumnsThatAreNeverNull() {
        List<Map<String, Object>> byId = rows(list(SUPPORT, "?sort=id&dir=asc"));
        List<String> ids = byId.stream().map(row -> (String) row.get("id")).toList();
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort(null);
        assertEquals(sorted, ids);
        List<Map<String, Object>> urgentFirst = rows(list(SUPPORT, "?sort=urgent&dir=desc"));
        urgentFirst.subList(0, TICKETS / 4).forEach(row -> assertEquals("true", cells(row).get(3)));
        // Without a schema snapshot the build knows only these are never null.
        TestResponse bad = app.client().as(SUPPORT).get("/admin/api/tickets?sort=email");
        assertEquals(400, bad.status());
        assertTrue(bad.body().contains("Tickets can't be sorted by 'email'. Sort by one of: id, urgent, createdAt."),
            bad.body());
    }

    @Test
    void pagesFollowOnWithoutRepeatsOrGaps() {
        Set<String> seen = new HashSet<>();
        String after = null;
        int pages = 0;
        do {
            Map<String, Object> page = list(SUPPORT, "?size=10" + (after == null ? "" : "&after=" + after));
            rows(page).forEach(row -> assertTrue(seen.add((String) row.get("id")), "shown twice: " + row));
            after = (String) page.get("next");
            pages++;
        } while (after != null);
        assertEquals(TICKETS, seen.size());
        assertEquals(3, pages);
    }

    @Test
    void staffSeeOnlyTheirTenantsRows() {
        assertEquals(List.of("QY-2001"), numbers(list(OTHER_TENANT, "")));
        assertEquals(404, app.client().as(OTHER_TENANT).get("/admin/api/tickets/" + first).status());
    }

    @Test
    void theDetailShowsEveryFieldWithEncryptedValuesAsStars() {
        TestResponse response = app.client().as(PII).get("/admin/api/tickets/" + first);
        assertEquals(200, response.status(), response.body());
        Map<String, Object> detail = json(response);
        assertEquals(first.toString(), detail.get("id"));
        assertEquals("HS-1001", detail.get("title"), "the list's first column names the row");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> values = (List<Map<String, Object>>) detail.get("values");
        assertEquals(List.of("id", "number", "email", "status", "urgent", "total", "note", "createdAt"),
            values.stream().map(v -> v.get("name")).toList());
        Map<String, Object> note = values.get(6);
        assertEquals("******", note.get("value"));
        assertEquals(true, note.get("masked"));
        assertEquals("customer0@harbour.example", values.get(2).get("value"));
        assertNotNull(values.get(7).get("value"));

        TestResponse missing = app.client().as(SUPPORT).get("/admin/api/tickets/" + UUID.randomUUID());
        assertEquals(404, missing.status());
        assertTrue(missing.body().contains("Tickets has no row with id"), missing.body());
        assertEquals(404, app.client().as(SUPPORT).get("/admin/api/tickets/not-an-id").status());
    }

    @Test
    void thePageHoldsNoDataAndIsNeverCached() {
        TestResponse page = app.client().anonymous().get("/admin");
        assertEquals(200, page.status());
        assertTrue(page.body().contains("data-title=\"Harbour Supply\""), page.body());
        assertEquals("no-store", page.header("Cache-Control").orElseThrow());
        assertTrue(page.header("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"));
    }

    @Test
    void theAdminIsOffUntilConfigTurnsItOn() {
        try (TestApp off = TestApp.builder(AppModule.class).property("marlin.admin.enabled", "false").start()) {
            assertEquals(404, off.client().anonymous().get("/admin").status());
            TestResponse api = off.client().as(ADMIN).get("/admin/api/tickets");
            assertEquals(404, api.status());
            assertTrue(api.body().contains("The admin is off. Set marlin.admin.enabled: true to turn it on."), api.body());
        }
    }

    private static List<String> numbers(Map<String, Object> listing) {
        return rows(listing).stream().map(row -> cells(row).getFirst()).toList();
    }
}
