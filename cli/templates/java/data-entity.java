package {{pkg}};

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/**
 * A row of {{table}}. Components map to snake_case columns (customerEmail to customer_email), and
 * an id left null gets a UUIDv7. Add the components you need, then run `marlin g migration`: with
 * db/schema.json in the project, it drafts the table from this record.
 */
@Table("{{table}}")
public record {{Name}}(@Id UUID id) {
}
