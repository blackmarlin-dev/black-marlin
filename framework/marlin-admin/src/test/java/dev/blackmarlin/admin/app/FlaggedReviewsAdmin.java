package dev.blackmarlin.admin.app;

import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.admin.AdminAction;
import dev.blackmarlin.admin.AdminScreen;
import dev.blackmarlin.admin.AdminSection;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.Optional;

/** Moderators keep or remove reviews customers flagged: a section whose rows come from code. */
@Admin
@Roles("admin")
public class FlaggedReviewsAdmin implements AdminSection {

    private static final AdminAction KEEP = new AdminAction("keep", "Keep", false, false);
    private static final AdminAction REMOVE = new AdminAction("remove", "Remove review", true, true);

    private final Reviews reviews;

    public FlaggedReviewsAdmin(Reviews reviews) {
        this.reviews = reviews;
    }

    @Override
    public List<AdminScreen.Column> columns() {
        return List.of(new AdminScreen.Column("author", "Author", "text", false),
            new AdminScreen.Column("text", "Text", "text", false));
    }

    @Override
    public List<AdminScreen.Filter> filters() {
        return List.of(new AdminScreen.Filter("status", "Status", List.of("open", "closed"), "open"));
    }

    @Override
    public Page list(Query query) {
        boolean open = query.filter("status").orElseThrow().equals("open");
        List<Reviews.Review> page = reviews.page(open, query.after(), query.size() + 1);
        List<Reviews.Review> shown = page.subList(0, Math.min(page.size(), query.size()));
        return new Page(shown.stream().map(r -> new AdminScreen.Row(r.id(), List.of(r.author(), r.text()))).toList(),
            page.size() > query.size() ? shown.getLast().id() : null);
    }

    @Override
    public Optional<Item> find(Principal caller, String id) {
        return reviews.find(id).map(this::item);
    }

    @Override
    public Item act(Principal caller, String id, String action, String reason) {
        return item(reviews.close(id, action.equals("keep") ? "kept" : "removed", caller.subject()
            + (reason == null ? "" : ": " + reason)));
    }

    private Item item(Reviews.Review review) {
        return new Item("Review by " + review.author(), List.of(
            new AdminScreen.Value("text", "Text", "text", review.text(), false),
            new AdminScreen.Value("outcome", "Outcome", "text", review.outcome(), false),
            new AdminScreen.Value("note", "Note", "text", review.note(), false)),
            review.outcome() == null ? List.of(KEEP, REMOVE) : List.of());
    }
}
