package {{basePkg}}.storage;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.storage.Storage;

/**
 * Where the app keeps files, configured under marlin.storage.files: a folder on disk (type local,
 * the default), an S3 bucket (type s3: AWS, Cloudflare R2, MinIO, RustFS...) or memory (tests).
 * The same code runs on each, and /health/ready checks the storage. Import this module to inject
 * Storage. Added by `marlin add storage`.
 */
@Module(exports = Storage.class)
public final class StorageModule {

    @Provides
    static Storage storage(Config config) {
        return Storage.fromConfig(config, "files");
    }
}
