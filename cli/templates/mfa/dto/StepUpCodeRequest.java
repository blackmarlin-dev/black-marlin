package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record StepUpCodeRequest(@NotBlank String method) {
}
