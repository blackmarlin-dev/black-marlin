package dev.blackmarlin.security;

import java.security.Key;
import java.security.interfaces.ECKey;
import java.security.interfaces.RSAKey;
import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * The JWS algorithms Marlin verifies, all with JDK crypto. {@code none} and the RSA-PSS family
 * aren't supported. Each algorithm only accepts keys of its own type, so a token can't switch an
 * RSA public key into an HMAC secret by changing its header.
 */
public enum JwtAlgorithm {
    HS256("HmacSHA256", Family.HMAC, 0),
    RS256("SHA256withRSA", Family.RSA, 0),
    RS384("SHA384withRSA", Family.RSA, 0),
    RS512("SHA512withRSA", Family.RSA, 0),
    ES256("SHA256withECDSAinP1363Format", Family.EC, 256),
    ES384("SHA384withECDSAinP1363Format", Family.EC, 384),
    ES512("SHA512withECDSAinP1363Format", Family.EC, 521);

    enum Family { HMAC, RSA, EC }

    private final String jca;
    private final Family family;
    private final int curveBits;

    JwtAlgorithm(String jca, Family family, int curveBits) {
        this.jca = jca;
        this.family = family;
        this.curveBits = curveBits;
    }

    String jca() {
        return jca;
    }

    Family family() {
        return family;
    }

    /** The algorithm named in a token header, if Marlin supports it. */
    static Optional<JwtAlgorithm> named(Object name) {
        for (JwtAlgorithm a : values()) {
            if (a.name().equals(name)) {
                return Optional.of(a);
            }
        }
        return Optional.empty();
    }

    /** True when {@code key} is the right kind for this algorithm: a secret for HS256, an RSA or EC public key otherwise. */
    boolean accepts(Key key) {
        return switch (family) {
            case HMAC -> key instanceof SecretKey;
            case RSA -> key instanceof RSAKey rsa && !(key instanceof SecretKey) && rsa.getModulus().bitLength() >= 2048;
            case EC -> key instanceof ECKey ec && ec.getParams().getCurve().getField().getFieldSize() == curveBits;
        };
    }
}
