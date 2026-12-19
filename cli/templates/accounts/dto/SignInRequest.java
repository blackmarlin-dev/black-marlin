package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record SignInRequest(@NotBlank String email, @NotBlank String password) {
}
