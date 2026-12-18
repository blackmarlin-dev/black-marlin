package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

@Table("authors")
public record Author(@Id UUID id, String name) {
}
