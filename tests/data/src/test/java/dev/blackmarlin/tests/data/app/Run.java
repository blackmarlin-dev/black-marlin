package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.StoredLowercase;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.tests.data.app.shared.RunState;
import java.util.UUID;

/** A row whose enum can't carry @Stored, so the app stores it by lowercase name (ADR 0102). */
@StoredLowercase(RunState.class)
@Table("runs")
public record Run(@Id UUID id, String name, RunState state) {
}
