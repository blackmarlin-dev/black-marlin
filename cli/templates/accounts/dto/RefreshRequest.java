package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record RefreshRequest(@NotBlank String refreshToken) {
}
