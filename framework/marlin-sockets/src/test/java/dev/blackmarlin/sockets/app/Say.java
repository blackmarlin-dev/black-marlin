package dev.blackmarlin.sockets.app;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

public record Say(@NotBlank @Size(max = 20) String text) {
}
