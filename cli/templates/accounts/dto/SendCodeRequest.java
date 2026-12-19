package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

/** method is email or sms. */
public record SendCodeRequest(@NotBlank String challenge, @NotBlank String method) {
}
