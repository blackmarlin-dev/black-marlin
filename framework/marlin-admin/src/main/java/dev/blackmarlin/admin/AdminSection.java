package dev.blackmarlin.admin;

import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * An admin screen whose rows come from code rather than an entity's table, such as a library's
 * moderation queue. Implement it in an {@code @Admin} class without {@code entity}, listed in a
 * module's {@code controllers}; the class is built with what its constructor asks for and its
 * access annotations guard every route, as for any {@code @Admin} class:
 *
 * <pre>{@code
 * @Admin(label = "Chat reports")
 * @Roles("admin")
 * public class ChatReportsAdmin implements AdminSection {
 *     private final Chat chat;
 *
 *     public ChatReportsAdmin(Chat chat) {
 *         this.chat = chat;
 *     }
 *     ...
 * }
 * }</pre>
 *
 * <p>The admin checks a request before calling the section: filter values are among the
 * filter's options, {@code size} is 1 to 200, and an action is one the row offers now, with a
 * reason when it needs one.
 */
public interface AdminSection {

    /**
     * What staff asked the list for.
     *
     * @param caller  who's asking
     * @param search  the search box's text, stripped; empty without one
     * @param filters each filter staff chose, by name, with one of its options
     * @param after   where the page starts, the {@code next} of the page before; null for the first
     * @param size    how many rows to give at most
     */
    record Query(Principal caller, String search, Map<String, String> filters, String after, int size) {

        public Query {
            Objects.requireNonNull(search, "search");
            filters = Map.copyOf(filters);
        }

        /** The option staff chose for {@code filter}, if any. */
        public Optional<String> filter(String filter) {
            return Optional.ofNullable(filters.get(filter));
        }
    }

    /**
     * One page of rows.
     *
     * @param rows each row's id and its cells, one per column
     * @param next what the next page starts after, or null on the last
     */
    record Page(List<AdminScreen.Row> rows, String next) {

        public Page {
            rows = List.copyOf(rows);
        }
    }

    /**
     * One row on its detail screen.
     *
     * @param title   names the row for staff, such as "Report from ada"
     * @param values  what the screen shows, in order
     * @param actions what staff can do to it now; none once there's nothing left to do
     */
    record Item(String title, List<AdminScreen.Value> values, List<AdminAction> actions) {

        public Item {
            Objects.requireNonNull(title, "title");
            values = List.copyOf(values);
            actions = List.copyOf(actions);
        }
    }

    /** The list's columns, in order; a section sorts its rows itself, so none is sortable. */
    List<AdminScreen.Column> columns();

    /** The filters above the list; each value a request gives is one of the filter's options. */
    default List<AdminScreen.Filter> filters() {
        return List.of();
    }

    /** Whether the list has a search box. */
    default boolean searchable() {
        return false;
    }

    /** One page of the list. */
    Page list(Query query) throws Exception;

    /** The row with {@code id}, or empty for a 404. */
    Optional<Item> find(Principal caller, String id) throws Exception;

    /**
     * Does {@code action} to the row with {@code id}: one of the actions {@link #find} offers for
     * it now, with the reason staff gave when it needs one.
     *
     * @return the row afterwards
     */
    default Item act(Principal caller, String id, String action, String reason) throws Exception {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " offers '" + action + "' but doesn't"
            + " implement act. Implement AdminSection.act to do it.");
    }
}
