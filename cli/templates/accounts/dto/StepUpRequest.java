package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record StepUpRequest(@NotBlank String method, @NotBlank String code) {
}
