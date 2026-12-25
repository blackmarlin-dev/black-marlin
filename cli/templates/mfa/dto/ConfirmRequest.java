package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record ConfirmRequest(@NotBlank String code) {
}
