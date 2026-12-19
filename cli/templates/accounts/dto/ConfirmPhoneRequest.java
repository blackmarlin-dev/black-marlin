package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record ConfirmPhoneRequest(@NotBlank String phone, @NotBlank String code) {
}
