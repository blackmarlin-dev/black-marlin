package dev.blackmarlin.webhooks;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.crypto.Mac;

/**
 * One sender's settings under {@code marlin.webhooks.incoming.<name>}, and the check of its
 * signatures. {@link VerifyWebhook} uses it; tests can too.
 */
public final class IncomingWebhook {

    /** The schemes known by name. */
    public static final List<String> SCHEMES = List.of("standard", "stripe", "github", "paystack", "hmac");

    /**
     * A request that passed: the key that identifies it among repeats.
     *
     * @param replayKey the sender's delivery id, or a hash of the signature when it sends none
     */
    public record Verified(String replayKey) {
    }

    /** Why a delivery whose signature isn't right is refused; the sender sees it in the 401. */
    static final String MISMATCH = "The webhook's signature doesn't match.";

    /** Why a request failed, as told to the sender in the 401. */
    public static final class Rejected extends Exception {
        Rejected(String message) {
            super(message, null, false, false);
        }
    }

    private final String name;
    private final String scheme;
    private final List<String> secrets;
    private final Duration tolerance;
    private final String header;
    private final String algorithm;
    private final String encoding;
    private final String prefix;
    private final String idHeader;

    private IncomingWebhook(String name, String scheme, List<String> secrets, Duration tolerance, String header, String algorithm,
                            String encoding, String prefix, String idHeader) {
        this.name = name;
        this.scheme = scheme;
        this.secrets = List.copyOf(secrets);
        this.tolerance = tolerance;
        this.header = header;
        this.algorithm = algorithm;
        this.encoding = encoding;
        this.prefix = prefix;
        this.idHeader = idHeader;
    }

    /**
     * Reads {@code marlin.webhooks.incoming.<name>}: {@code scheme} (default: the name, when it's
     * a scheme), {@code secret}, {@code previous-secret} while rotating, {@code tolerance}, and for
     * {@code hmac}: {@code header}, {@code algorithm} (sha256, sha512 or sha1), {@code encoding}
     * (hex or base64), {@code prefix} and {@code id-header}.
     *
     * @throws ConfigException when a setting is missing or can't work, naming the fix
     */
    public static IncomingWebhook fromConfig(Config config, String name) {
        String at = "marlin.webhooks.incoming." + name;
        String scheme = config.get(at + ".scheme").map(s -> s.strip().toLowerCase(Locale.ROOT))
            .orElse(SCHEMES.contains(name) && !name.equals("hmac") ? name : null);
        if (scheme == null) {
            throw new ConfigException("@VerifyWebhook(\"" + name + "\") needs " + at + ".scheme: one of standard, stripe, github,"
                + " paystack or hmac. (It can be left out when the name is the scheme, such as @VerifyWebhook(\"stripe\").)");
        }
        if (!SCHEMES.contains(scheme)) {
            throw new ConfigException(at + ".scheme is " + scheme + "; use standard, stripe, github, paystack or hmac.");
        }
        String secret = config.get(at + ".secret").map(String::strip).filter(s -> !s.isEmpty()).orElseThrow(() -> new ConfigException(
            "@VerifyWebhook(\"" + name + "\") needs the sender's signing secret in " + at + ".secret. Set it from an environment"
                + " variable, such as secret: ${" + name.toUpperCase(Locale.ROOT).replace('-', '_') + "_WEBHOOK_SECRET}, and put the"
                + " value from the sender's dashboard in .env or your secret store."));
        List<String> secrets = new ArrayList<>(List.of(secret));
        config.get(at + ".previous-secret").map(String::strip).filter(s -> !s.isEmpty()).ifPresent(secrets::add);
        Duration tolerance = config.getDuration(at + ".tolerance", Duration.ofMinutes(5));
        if (scheme.equals("standard")) {
            for (String s : secrets) {
                try {
                    StandardWebhooks.key(s);
                } catch (IllegalArgumentException e) {
                    throw new ConfigException(at + ": " + e.getMessage());
                }
            }
        }
        String header = null;
        String algorithm = null;
        String encoding = null;
        String prefix = "";
        String idHeader = config.get(at + ".id-header").map(String::strip).filter(s -> !s.isEmpty()).orElse(null);
        if (scheme.equals("hmac")) {
            header = config.get(at + ".header").map(String::strip).filter(s -> !s.isEmpty()).orElseThrow(() -> new ConfigException(
                at + ".header names the header with the signature, such as X-Signature; the hmac scheme needs it."));
            String alg = config.getString(at + ".algorithm", "sha256").strip().toLowerCase(Locale.ROOT);
            algorithm = switch (alg) {
                case "sha256" -> "HmacSHA256";
                case "sha512" -> "HmacSHA512";
                case "sha1" -> "HmacSHA1";
                default -> throw new ConfigException(at + ".algorithm is " + alg + "; use sha256, sha512 or sha1.");
            };
            encoding = config.getString(at + ".encoding", "hex").strip().toLowerCase(Locale.ROOT);
            if (!encoding.equals("hex") && !encoding.equals("base64")) {
                throw new ConfigException(at + ".encoding is " + encoding + "; use hex or base64.");
            }
            prefix = config.getString(at + ".prefix", "");
        }
        return new IncomingWebhook(name, scheme, secrets, tolerance, header, algorithm, encoding, prefix, idHeader);
    }

    public String name() {
        return name;
    }

    public String scheme() {
        return scheme;
    }

    /**
     * Checks a request's signature, and its timestamp where the scheme sends one.
     *
     * @throws Rejected naming what's wrong
     */
    public Verified verify(Context ctx, byte[] body, Instant now) throws Rejected {
        return switch (scheme) {
            case "standard" -> standard(ctx, body, now);
            case "stripe" -> stripe(ctx, body, now);
            case "github" -> hex(ctx, body, "X-Hub-Signature-256", "sha256=", "HmacSHA256", "X-GitHub-Delivery");
            case "paystack" -> hex(ctx, body, "X-Paystack-Signature", "", "HmacSHA512", null);
            default -> custom(ctx, body);
        };
    }

    private Verified standard(Context ctx, byte[] body, Instant now) throws Rejected {
        String id = first(ctx, StandardWebhooks.ID, "svix-id");
        String timestamp = first(ctx, StandardWebhooks.TIMESTAMP, "svix-timestamp");
        String signature = first(ctx, StandardWebhooks.SIGNATURE, "svix-signature");
        if (id == null || timestamp == null || signature == null) {
            throw new Rejected("The webhook needs the webhook-id, webhook-timestamp and webhook-signature headers.");
        }
        long ts = recent(timestamp, now);
        for (String secret : secrets) {
            if (StandardWebhooks.verify(secret, id, ts, body, signature)) {
                return new Verified(id);
            }
        }
        throw new Rejected(MISMATCH);
    }

    private Verified stripe(Context ctx, byte[] body, Instant now) throws Rejected {
        String header = ctx.header("Stripe-Signature").orElseThrow(() -> new Rejected("The webhook needs the Stripe-Signature header."));
        String timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.strip().split("=", 2);
            if (kv.length == 2 && kv[0].equals("t")) {
                timestamp = kv[1];
            } else if (kv.length == 2 && kv[0].equals("v1")) {
                signatures.add(kv[1]);
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw new Rejected("The Stripe-Signature header needs t= and v1= parts.");
        }
        recent(timestamp, now);
        for (String secret : secrets) {
            Mac mac = StandardWebhooks.Hmac.mac("HmacSHA256", secret.getBytes(StandardCharsets.UTF_8));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            byte[] expected = mac.doFinal(body);
            for (String given : signatures) {
                if (equalHex(expected, given)) {
                    return new Verified("t" + timestamp + ":" + sha256(header));
                }
            }
        }
        throw new Rejected(MISMATCH);
    }

    private Verified hex(Context ctx, byte[] body, String header, String prefix, String algorithm, String idHeader) throws Rejected {
        String given = ctx.header(header).orElseThrow(() -> new Rejected("The webhook needs the " + header + " header."));
        if (!given.startsWith(prefix)) {
            throw new Rejected("The " + header + " header starts with " + prefix + ".");
        }
        String value = given.substring(prefix.length());
        for (String secret : secrets) {
            byte[] expected = StandardWebhooks.Hmac.mac(algorithm, secret.getBytes(StandardCharsets.UTF_8)).doFinal(body);
            if (equalHex(expected, value)) {
                return new Verified(replayKey(ctx, idHeader, given));
            }
        }
        throw new Rejected(MISMATCH);
    }

    private Verified custom(Context ctx, byte[] body) throws Rejected {
        String given = ctx.header(header).orElseThrow(() -> new Rejected("The webhook needs the " + header + " header."));
        if (!given.startsWith(prefix)) {
            throw new Rejected("The " + header + " header starts with " + prefix + ".");
        }
        String value = given.substring(prefix.length()).strip();
        for (String secret : secrets) {
            byte[] expected = StandardWebhooks.Hmac.mac(algorithm, secret.getBytes(StandardCharsets.UTF_8)).doFinal(body);
            boolean match;
            if (encoding.equals("hex")) {
                match = equalHex(expected, value);
            } else {
                byte[] decoded;
                try {
                    decoded = Base64.getDecoder().decode(value);
                } catch (IllegalArgumentException e) {
                    decoded = new byte[0];
                }
                match = MessageDigest.isEqual(expected, decoded);
            }
            if (match) {
                return new Verified(replayKey(ctx, idHeader, given));
            }
        }
        throw new Rejected(MISMATCH);
    }

    private String replayKey(Context ctx, String schemeIdHeader, String signature) {
        String id = idHeader != null ? ctx.header(idHeader).orElse(null) : schemeIdHeader == null ? null : ctx.header(schemeIdHeader).orElse(null);
        return id != null && !id.isBlank() ? id : "sig:" + sha256(signature);
    }

    private long recent(String timestamp, Instant now) throws Rejected {
        long ts;
        try {
            ts = Long.parseLong(timestamp.strip());
        } catch (NumberFormatException e) {
            throw new Rejected("The webhook's timestamp isn't a number of seconds.");
        }
        long age = now.getEpochSecond() - ts;
        if (Math.abs(age) > tolerance.toSeconds()) {
            throw new Rejected("The webhook's timestamp is " + Math.abs(age) + "s " + (age > 0 ? "old" : "ahead") + "; it must be within "
                + tolerance.toSeconds() + "s (marlin.webhooks.incoming." + name + ".tolerance). Check the server clocks.");
        }
        return ts;
    }

    private static String first(Context ctx, String header, String fallback) {
        Optional<String> value = ctx.header(header);
        return value.or(() -> ctx.header(fallback)).orElse(null);
    }

    private static boolean equalHex(byte[] expected, String given) {
        byte[] decoded;
        try {
            decoded = HexFormat.of().parseHex(given.strip().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, decoded);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String fingerprint(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
