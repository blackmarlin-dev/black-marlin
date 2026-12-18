package dev.blackmarlin.core.http;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Which fields of a form take files, and how large each may be. The generated wiring builds one
 * per {@code @Form} record from its {@code Upload} components and {@code @MaxSize}. File parts in
 * other fields are skipped without being stored.
 */
public final class FormSpec {

    /** Takes files in any field, each up to {@code marlin.uploads.max-file-size}. */
    public static final FormSpec ANY = new FormSpec(true);

    record FileField(long maxSize, int maxCount, String limitName) {
    }

    private final boolean any;
    private final Map<String, FileField> files = new LinkedHashMap<>();

    private FormSpec(boolean any) {
        this.any = any;
    }

    /** A form that takes no files until {@link #file} or {@link #files} adds a field. */
    public static FormSpec of() {
        return new FormSpec(false);
    }

    /**
     * Takes one file in {@code field}.
     *
     * @param field   the field name
     * @param maxSize the largest file in bytes, or {@code -1} for {@code marlin.uploads.max-file-size}
     * @return this spec
     */
    public FormSpec file(String field, long maxSize) {
        files.put(field, new FileField(maxSize, 1, maxSize < 0 ? null : "@MaxSize"));
        return this;
    }

    /**
     * Takes several files in {@code field}.
     *
     * @param field    the field name
     * @param maxSize  the largest file in bytes, or {@code -1} for {@code marlin.uploads.max-file-size}
     * @param maxCount the most files, or {@code -1} for no limit beyond the part count
     * @return this spec
     */
    public FormSpec files(String field, long maxSize, int maxCount) {
        files.put(field, new FileField(maxSize, maxCount < 0 ? Integer.MAX_VALUE : maxCount, maxSize < 0 ? null : "@MaxSize"));
        return this;
    }

    /** The field's rule, or {@code null} when files in it are skipped. */
    FileField field(String name) {
        FileField declared = files.get(name);
        return declared != null ? declared : any ? new FileField(-1, Integer.MAX_VALUE, null) : null;
    }

    /** Bytes the declared files may need together, so a request that fits them isn't refused. */
    long declaredBytes() {
        long total = 0;
        for (FileField f : files.values()) {
            if (f.maxSize() > 0 && f.maxCount() != Integer.MAX_VALUE) {
                total = Math.addExact(total, Math.multiplyExact(f.maxSize(), (long) f.maxCount()));
            }
        }
        return total;
    }
}
