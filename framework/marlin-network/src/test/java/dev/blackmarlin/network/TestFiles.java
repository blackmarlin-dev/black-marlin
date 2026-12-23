package dev.blackmarlin.network;

/** The test IP files, for the test app's module in another package. */
public final class TestFiles {

    private TestFiles() {
    }

    public static byte[] asn() {
        return MmdbWriter.asn();
    }

    public static byte[] city() {
        return MmdbWriter.city();
    }
}
