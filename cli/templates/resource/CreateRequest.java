package {{pkg}};

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/** Checked before the controller runs; a bad request gets a 400 listing every invalid field. */
public record Create{{Singular}}Request(@NotBlank @Size(max = 200) String name) {
}
