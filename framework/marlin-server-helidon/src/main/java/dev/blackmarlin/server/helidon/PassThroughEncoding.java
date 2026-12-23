package dev.blackmarlin.server.helidon;

import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncoder;
import io.helidon.http.encoding.ContentEncoding;
import java.util.Set;

/**
 * Lets request bodies with a {@code Content-Encoding} through to Marlin as they were sent, which
 * gunzips them when {@code marlin.server.compression.requests} is on and answers 415 when it isn't
 * (ADR 0052), as the JDK engine does. Without it, Helidon answers 400 itself, since it has no
 * decoders. It never encodes responses: Marlin compresses those before they reach the engine.
 */
final class PassThroughEncoding implements ContentEncoding {

    /** The codings Marlin answers for; anything else Helidon refuses with 400. */
    private static final Set<String> IDS = Set.of("gzip", "x-gzip", "deflate", "br", "zstd", "compress");

    @Override
    public Set<String> ids() {
        return IDS;
    }

    @Override
    public boolean supportsEncoding() {
        return false;
    }

    @Override
    public boolean supportsDecoding() {
        return true;
    }

    @Override
    public ContentDecoder decoder() {
        return ContentDecoder.NO_OP;
    }

    @Override
    public ContentEncoder encoder() {
        return ContentEncoder.NO_OP;
    }

    @Override
    public String name() {
        return "marlin-pass-through";
    }

    @Override
    public String type() {
        return "marlin-pass-through";
    }
}
