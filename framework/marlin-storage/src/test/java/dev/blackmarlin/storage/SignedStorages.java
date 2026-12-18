package dev.blackmarlin.storage;

import java.time.Clock;

/** Memory storages with signed URLs on a chosen clock, for tests outside this package. */
public final class SignedStorages {

    /** The policy signed downloads are served with. */
    public static final String SANDBOX = StorageFeature.SANDBOX;

    private SignedStorages() {
    }

    public static MemoryStorage memory(String name, String key, long maxUpload, Clock clock) {
        return new MemoryStorage(name, new SignedUrls(name, key, "", maxUpload, clock), clock);
    }
}
