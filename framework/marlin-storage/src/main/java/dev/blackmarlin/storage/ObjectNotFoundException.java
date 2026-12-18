package dev.blackmarlin.storage;

import dev.blackmarlin.core.http.HttpStatusException;

/**
 * No file at a key. Uncaught in a route, it answers 404, so a download route can pass a key
 * straight to {@link Storage#download(String)}.
 */
public final class ObjectNotFoundException extends HttpStatusException {

    private final String key;

    public ObjectNotFoundException(String storage, String key) {
        super(404, "No file at '" + key + "' in storage '" + storage + "'");
        this.key = key;
    }

    public String key() {
        return key;
    }
}
