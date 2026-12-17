package {{pkg}};

import dev.blackmarlin.core.http.HttpStatusException;

/** Sent to clients as an RFC 9457 problem with status {{status}}. */
public class {{Name}}Exception extends HttpStatusException {

    private static final long serialVersionUID = 1L;

    public {{Name}}Exception(String message) {
        super({{status}}, message);
    }
}
