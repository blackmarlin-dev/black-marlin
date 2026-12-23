package dev.blackmarlin.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/**
 * Argon2id password hashes in PHC format ({@code $argon2id$v=19$m=19456,t=2,p=1$salt$hash}),
 * computed with Bouncy Castle. The defaults are OWASP's minimum: 19 MiB of memory, 2 iterations,
 * 1 lane. Raise them as far as sign-in latency allows; hashes made with older settings still
 * verify, and {@link #needsRehash} tells the caller to store a new one.
 */
public final class PasswordHasher {

    private static final Pattern PHC = Pattern.compile(
        "\\$argon2id\\$v=19\\$m=(\\d+),t=(\\d+),p=(\\d+)\\$([A-Za-z0-9+/]+)\\$([A-Za-z0-9+/]+)");
    private static final Base64.Encoder ENCODER = Base64.getEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getDecoder();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final int memoryKiB;
    private final int iterations;
    private final int parallelism;

    private PasswordHasher(int memoryKiB, int iterations, int parallelism) {
        if (memoryKiB < 19 * 1024 || iterations < 2 || parallelism < 1) {
            throw new IllegalArgumentException("Argon2id settings below OWASP's minimum (19456 KiB, 2 iterations, 1 lane):"
                + " m=" + memoryKiB + ", t=" + iterations + ", p=" + parallelism + ". Raise them.");
        }
        this.memoryKiB = memoryKiB;
        this.iterations = iterations;
        this.parallelism = parallelism;
    }

    /** OWASP's minimum settings: 19 MiB, 2 iterations, 1 lane. */
    public static PasswordHasher argon2id() {
        return new PasswordHasher(19 * 1024, 2, 1);
    }

    public static PasswordHasher argon2id(int memoryKiB, int iterations, int parallelism) {
        return new PasswordHasher(memoryKiB, iterations, parallelism);
    }

    /** A new hash with a random 16-byte salt. */
    public String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] hash = derive(password, salt, memoryKiB, iterations, parallelism, 32);
        return "$argon2id$v=19$m=" + memoryKiB + ",t=" + iterations + ",p=" + parallelism + "$"
            + ENCODER.encodeToString(salt) + "$" + ENCODER.encodeToString(hash);
    }

    /** True when {@code password} produced {@code phc}. A malformed hash never matches. */
    public boolean verify(String password, String phc) {
        Matcher m = phc == null ? null : PHC.matcher(phc);
        if (m == null || !m.matches()) {
            return false;
        }
        try {
            byte[] expected = DECODER.decode(m.group(5));
            byte[] actual = derive(password, DECODER.decode(m.group(4)), Integer.parseInt(m.group(1)),
                Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), expected.length);
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException e) {      // bad base64, numbers out of range, salt too short
            return false;
        }
    }

    /** True when {@code phc} was made with weaker settings than this hasher's. */
    public boolean needsRehash(String phc) {
        Matcher m = phc == null ? null : PHC.matcher(phc);
        return m == null || !m.matches() || Integer.parseInt(m.group(1)) < memoryKiB || Integer.parseInt(m.group(2)) < iterations
            || Integer.parseInt(m.group(3)) < parallelism;
    }

    private static byte[] derive(String password, byte[] salt, int memoryKiB, int iterations, int parallelism, int length) {
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memoryKiB)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .withSalt(salt)
            .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] out = new byte[length];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), out);
        return out;
    }
}
