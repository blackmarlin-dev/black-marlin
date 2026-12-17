package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.HttpStatusException;

@Injectable
public class {{Name}}Validator {

    public void validate(String value) {
        if (value == null || value.isBlank()) {
            throw HttpStatusException.badRequest("{{name}}: a value is required");
        }
    }
}
