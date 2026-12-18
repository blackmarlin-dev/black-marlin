package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

@Table("chapters")
public record Chapter(@Id UUID id, UUID bookId, int number, String title) {
}
