package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;

@Table("world")
public record World(@Id Integer id, int randomNumber) {
}
