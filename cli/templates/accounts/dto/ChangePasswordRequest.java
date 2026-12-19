package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
}
