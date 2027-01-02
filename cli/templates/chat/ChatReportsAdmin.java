package {{pkg}};

import dev.blackmarlin.admin.Admin;
import dev.blackmarlin.admin.AdminAction;
import dev.blackmarlin.admin.AdminScreen.Column;
import dev.blackmarlin.admin.AdminScreen.Filter;
import dev.blackmarlin.admin.AdminScreen.Row;
import dev.blackmarlin.admin.AdminScreen.Value;
import dev.blackmarlin.admin.AdminSection;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.chat.ChatMessage;
import dev.blackmarlin.chat.MessageVersion;
import dev.blackmarlin.chat.Report;
import dev.blackmarlin.chat.ReportPage;
import dev.blackmarlin.chat.ReportView;
import dev.blackmarlin.chat.ResolveReport;
import dev.blackmarlin.core.access.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reported chat messages in the admin screen (ADR 0098, 0099), at /admin under "Chat reports":
 * open reports oldest first, each with the message as it was reported, as it is now and its
 * earlier texts. Moderators dismiss a report or delete the message for everyone, saying why;
 * the reason is kept as the report's resolution. Added because the app has chat and admin.
 */
@Admin(label = "Chat reports")
@Roles("admin")
public class ChatReportsAdmin implements AdminSection {

    private static final AdminAction DISMISS = new AdminAction("dismiss", "Dismiss report", false, true);
    private static final AdminAction DELETE = new AdminAction("delete-message", "Delete message for everyone", true, true);

    private final Chat chat;

    public ChatReportsAdmin(Chat chat) {
        this.chat = chat;
    }

    @Override
    public List<Column> columns() {
        return List.of(
            new Column("createdAt", "Reported", "datetime", false),
            new Column("text", "Message", "text", false),
            new Column("reason", "Reason", "text", false),
            new Column("sender", "Sender", "text", false),
            new Column("status", "Status", "enum", false));
    }

    @Override
    public List<Filter> filters() {
        return List.of(new Filter("status", "Status", List.of("open", "resolved"), "open"));
    }

    @Override
    public Page list(Query query) {
        boolean open = query.filter("status").orElse("open").equals("open");
        ReportPage page = chat.reportPage(open, query.size(), query.after());
        List<Row> rows = page.reports().stream().map(view -> {
            Report r = view.report();
            return new Row(r.id().toString(), Arrays.asList(r.createdAt().toString(), r.text(), r.reason(),
                r.sender(), status(r)));
        }).toList();
        return new Page(rows, page.next());
    }

    @Override
    public Optional<Item> find(Principal caller, String id) {
        UUID reportId;
        try {
            reportId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return chat.reportById(reportId).map(this::item);
    }

    @Override
    public Item act(Principal caller, String id, String action, String reason) {
        boolean delete = action.equals(DELETE.name());
        String resolution = (delete ? "Deleted for everyone: " : "Dismissed: ") + reason;
        return item(chat.resolve(caller.subject(), UUID.fromString(id), new ResolveReport(resolution, delete)));
    }

    private Item item(ReportView view) {
        Report r = view.report();
        ChatMessage now = view.message();
        List<Value> values = new ArrayList<>(List.of(
            text("status", "Status", "enum", status(r)),
            text("createdAt", "Reported", "datetime", r.createdAt().toString()),
            text("reporter", "Reporter", "text", r.reporter()),
            text("reason", "Reason", "text", r.reason()),
            text("sender", "Sender", "text", r.sender()),
            text("conversationId", "Conversation", "id", r.conversationId().toString()),
            text("text", "Message when reported", "text", r.text()),
            text("now", "Message now", "text", now == null ? "Removed by retention"
                : now.deletedAt() != null ? "Deleted" : now.text())));
        for (MessageVersion version : view.versions()) {
            values.add(text("version" + version.version(), "Earlier text " + version.version(), "text", version.text()));
        }
        if (r.resolvedAt() != null) {
            values.add(text("resolvedAt", "Resolved", "datetime", r.resolvedAt().toString()));
            values.add(text("resolvedBy", "Resolved by", "text", r.resolvedBy()));
            values.add(text("resolution", "Resolution", "text", r.resolution()));
        }
        List<AdminAction> actions = r.resolvedAt() != null ? List.of()
            : now != null && now.deletedAt() == null ? List.of(DISMISS, DELETE) : List.of(DISMISS);
        return new Item(title(r), values, actions);
    }

    /** The reporter's reason, shortened, names the report for moderators. */
    private static String title(Report r) {
        if (r.reason() == null || r.reason().isBlank()) {
            return "Report without a reason";
        }
        String reason = r.reason().strip();
        return reason.length() <= 60 ? reason : reason.substring(0, 59) + "…";
    }

    private static String status(Report r) {
        return r.resolvedAt() == null ? "open" : "resolved";
    }

    private static Value text(String name, String label, String kind, String value) {
        return new Value(name, label, kind, value, false);
    }
}
