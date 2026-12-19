package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

/** The one-time code of mode=code. */
public record ExchangeRequest(@NotBlank String code) {
}
