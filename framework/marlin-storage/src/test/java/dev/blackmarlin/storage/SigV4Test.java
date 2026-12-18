package dev.blackmarlin.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The examples in AWS's S3 SigV4 documentation, signed with its example credentials. */
class SigV4Test {

    private final SigV4 aws = new SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", null, "us-east-1", "s3",
        Clock.fixed(Instant.parse("2013-05-24T00:00:00Z"), ZoneOffset.UTC));

    private static String signature(Map<String, String> headers) {
        String auth = headers.get("Authorization");
        return auth.substring(auth.indexOf("Signature=") + "Signature=".length());
    }

    @Test
    void signsAGetWithARange() {
        Map<String, String> headers = aws.sign("GET", URI.create("https://examplebucket.s3.amazonaws.com/test.txt"),
            Map.of("Range", "bytes=0-9"), SigV4.EMPTY_SHA256);

        assertEquals("20130524T000000Z", headers.get("x-amz-date"));
        assertEquals(SigV4.EMPTY_SHA256, headers.get("x-amz-content-sha256"));
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
            + " SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
            + " Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", headers.get("Authorization"));
    }

    @Test
    void signsAPutWithAnEncodedKeyAndAHashedBody() {
        byte[] body = "Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8);
        Map<String, String> sent = new LinkedHashMap<>();
        sent.put("Date", "Fri, 24 May 2013 00:00:00 GMT");
        sent.put("x-amz-storage-class", "REDUCED_REDUNDANCY");

        String hash = SigV4.sha256Hex(body);
        Map<String, String> headers = aws.sign("PUT", URI.create("https://examplebucket.s3.amazonaws.com/test%24file.text"), sent, hash);

        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", hash);
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", signature(headers));
    }

    @Test
    void sortsAndEncodesTheQuery() {
        Map<String, String> lifecycle = aws.sign("GET", URI.create("https://examplebucket.s3.amazonaws.com/?lifecycle"), Map.of(),
            SigV4.EMPTY_SHA256);
        Map<String, String> list = aws.sign("GET", URI.create("https://examplebucket.s3.amazonaws.com/?max-keys=2&prefix=J"), Map.of(),
            SigV4.EMPTY_SHA256);

        assertEquals("fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543", signature(lifecycle));
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", signature(list));
    }

    @Test
    void presignsAGet() {
        URI url = aws.presign("GET", URI.create("https://examplebucket.s3.amazonaws.com/test.txt"), Map.of(), Duration.ofDays(1));

        assertEquals("https://examplebucket.s3.amazonaws.com/test.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256"
            + "&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request&X-Amz-Date=20130524T000000Z"
            + "&X-Amz-Expires=86400&X-Amz-SignedHeaders=host"
            + "&X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404", url.toString());
    }

    @Test
    void presignedUrlsLastAtMostSevenDays() {
        URI object = URI.create("https://examplebucket.s3.amazonaws.com/test.txt");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> aws.presign("GET", object, Map.of(), Duration.ofDays(8)));
        assertTrue(e.getMessage().contains("between 1 second and 7 days"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> aws.presign("GET", object, Map.of(), Duration.ZERO));
    }

    @Test
    void temporaryCredentialsSendTheirToken() {
        SigV4 temporary = new SigV4("AKIA", "secret", "token/with+chars", "eu-west-1", "s3",
            Clock.fixed(Instant.parse("2013-05-24T00:00:00Z"), ZoneOffset.UTC));
        URI object = URI.create("https://b.s3.eu-west-1.amazonaws.com/a.txt");

        Map<String, String> headers = temporary.sign("GET", object, Map.of(), SigV4.EMPTY_SHA256);
        URI url = temporary.presign("GET", object, Map.of(), Duration.ofMinutes(5));

        assertEquals("token/with+chars", headers.get("x-amz-security-token"));
        assertTrue(headers.get("Authorization").contains("x-amz-security-token"), "the token is signed");
        assertTrue(url.getRawQuery().contains("X-Amz-Security-Token=token%2Fwith%2Bchars"), url.toString());
    }

    @Test
    void theHostHasItsPortOnlyWhenItIsNotTheDefault() {
        assertEquals("localhost:9000", SigV4.host(URI.create("http://localhost:9000/b/k")));
        assertEquals("s3.amazonaws.com", SigV4.host(URI.create("https://s3.amazonaws.com:443/b")));
        assertEquals("s3.amazonaws.com", SigV4.host(URI.create("http://s3.amazonaws.com:80/b")));
    }

    @Test
    void keysAreEncodedButKeepTheirSlashes() {
        assertEquals("reports/Q1%20r%C3%A9sum%C3%A9%2B%26.pdf", SigV4.encode("reports/Q1 résumé+&.pdf", false));
        assertEquals("a%2Fb", SigV4.encode("a/b", true));
    }
}
