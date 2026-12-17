package {{pkg}};

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.UUID;

public class {{Singular}}NotFoundException extends HttpStatusException {

    private static final long serialVersionUID = 1L;

    public {{Singular}}NotFoundException(UUID id) {
        super(404, "{{Singular}} " + id + " not found");
    }
}
