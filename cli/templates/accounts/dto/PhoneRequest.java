package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

public record PhoneRequest(@NotBlank String phone) {
}
