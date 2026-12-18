package dev.blackmarlin.storage;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Serves the signed URLs of the app's local and memory storages at
 * {@code /_marlin/storage/<name>}: {@code GET} downloads a file and {@code PUT} uploads one, each
 * only with a valid, unexpired signature. S3 storages sign URLs that S3 answers itself, so they
 * need nothing here.
 */
public final class StorageFeature implements Feature {

    /**
     * Files are served from the app's own origin, so a stored HTML or SVG file must not run
     * script there.
     */
    static final String SANDBOX = "sandbox; default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'";

    @Override
    public String name() {
        return "storage";
    }

    @Override
    public void install(MarlinApp app) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<String, Storage> byName = new LinkedHashMap<>();
        for (Object bean : app.container().all().values()) {
            if (bean instanceof Storage storage && seen.add(storage)) {
                Storage other = byName.putIfAbsent(storage.name(), storage);
                if (other != null) {
                    throw new IllegalStateException("Two storages are named '" + storage.name() + "'. Give each its own name, such"
                        + " as Storage.fromConfig(config, \"avatars\") and Storage.fromConfig(config, \"exports\").");
                }
            }
        }
        byName.forEach((name, storage) -> {
            SignedUrls urls = switch (storage) {
                case LocalStorage local -> local.signedUrls();
                case MemoryStorage memory -> memory.signedUrls();
                default -> null;
            };
            if (urls != null && urls.enabled()) {
                serve(app, storage, urls);
            }
        });
    }

    private static void serve(MarlinApp app, Storage storage, SignedUrls urls) {
        String path = SignedUrls.PATH + storage.name();
        String source = "marlin-storage#" + storage.name();
        app.internalRoute(HttpMethod.GET, path, ctx -> {
            String key = verified(ctx, urls, "GET", "");
            ctx.header("X-Content-Type-Options", "nosniff");
            ctx.header("Content-Security-Policy", SANDBOX);
            ctx.download(storage.download(key).inline());
        }, source);
        app.internalRoute(HttpMethod.PUT, path, ctx -> {
            String type = ctx.header("Content-Type").orElse("");
            String key = verified(ctx, urls, "PUT", type);
            // Checks Content-Length first: 400 when it isn't a number, 413 when it's over the limit.
            java.io.InputStream body = ctx.bodyStream(urls.maxUpload(), "marlin.storage." + storage.name() + ".max-upload-size");
            long length = ctx.header("Content-Length").map(String::strip).map(Long::parseLong).orElse(-1L);
            StoredObject stored = storage.put(key, body, length, type);
            if (stored.etag() != null) {
                ctx.header("ETag", stored.etag());
            }
            ctx.noContent();
        }, source);
    }

    private static String verified(Context ctx, SignedUrls urls, String method, String contentType) {
        String key = ctx.query("key").orElse(null);
        if (!urls.verify(method, key, contentType, ctx.query("expires").orElse(null), ctx.query("signature").orElse(null))) {
            throw new HttpStatusException(403, "This link is invalid or has expired. Ask the app for a new one."
                + ("PUT".equals(method) ? " An upload must send the Content-Type it was signed for." : ""));
        }
        try {
            return Keys.check(key);
        } catch (IllegalArgumentException e) {
            throw HttpStatusException.badRequest(e.getMessage());
        }
    }
}
