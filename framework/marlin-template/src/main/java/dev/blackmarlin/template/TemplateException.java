package dev.blackmarlin.template;

/** A template that's missing or failed to render; the message names the template and the fix. */
public class TemplateException extends RuntimeException {

    public TemplateException(String message) {
        super(message);
    }

    public TemplateException(String message, Throwable cause) {
        super(message, cause);
    }
}
