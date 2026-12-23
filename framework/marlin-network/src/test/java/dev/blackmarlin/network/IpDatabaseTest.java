package dev.blackmarlin.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The reader for MaxMind-format files, against files MmdbWriter builds. */
class IpDatabaseTest {

    @ParameterizedTest
    @ValueSource(ints = {24, 28, 32})
    void findsIpv4AndIpv6NetworksAtEveryRecordSize(int recordSize) {
        IpDatabase db = IpDatabase.of(new MmdbWriter(recordSize, 6, "GeoLite2-ASN")
            .insert("41.58.0.0/16", Map.of("autonomous_system_number", 29465L, "autonomous_system_organization", "MTN NIGERIA"))
            .insert("2c0f:f4c0::/32", Map.of("autonomous_system_number", 37148L, "autonomous_system_organization", "Globacom"))
            .build());

        assertEquals(29465L, db.lookup("41.58.3.4").orElseThrow().get("autonomous_system_number"));
        assertEquals("MTN NIGERIA", db.lookup("41.58.255.255").orElseThrow().get("autonomous_system_organization"));
        // An IPv4 address written as IPv6 finds the same network.
        assertEquals(29465L, db.lookup("::ffff:41.58.3.4").orElseThrow().get("autonomous_system_number"));
        assertEquals("Globacom", db.lookup("2c0f:f4c0:1::9").orElseThrow().get("autonomous_system_organization"));
        assertTrue(db.lookup("41.59.0.1").isEmpty());
        assertTrue(db.lookup("2001:db8::1").isEmpty());
        assertTrue(db.lookup("not-an-address").isEmpty());
        assertTrue(db.lookup("example.com").isEmpty(), "never a DNS lookup");
        assertEquals("GeoLite2-ASN", db.type());
        assertEquals(Instant.ofEpochSecond(1_766_448_000L), db.built().orElseThrow());
    }

    @Test
    void anIpv4FileHasNoIpv6Answers() {
        IpDatabase db = IpDatabase.of(new MmdbWriter(24, 4, "Test-IPv4").insert("10.0.0.0/8", Map.of("name", "ten")).build());
        assertEquals("ten", db.lookup("10.1.2.3").orElseThrow().get("name"));
        assertTrue(db.lookup("2c0f:f4c0::1").isEmpty());
    }

    @Test
    void readsEveryTypeOfValue() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("double", 6.4474);
        record.put("float", 1.5f);
        record.put("yes", true);
        record.put("no", false);
        record.put("negative", -42);
        record.put("small", 7L);
        record.put("uint32", 4_000_000_000L);
        record.put("uint64", 1L << 40);
        record.put("uint128", new BigInteger("340282366920938463463374607431768211455"));
        record.put("bytes", new byte[] {1, 2, 3});
        record.put("list", List.of("a", "b", List.of(1L)));
        record.put("nested", Map.of("names", Map.of("en", "Lagos")));
        record.put("long text", "x".repeat(70_000));
        IpDatabase db = IpDatabase.of(new MmdbWriter(32, 6, "Types").insert("1.2.3.0/24", record).build());

        Map<String, Object> found = db.lookup("1.2.3.4").orElseThrow();
        assertEquals(6.4474, found.get("double"));
        assertEquals(1.5f, found.get("float"));
        assertEquals(true, found.get("yes"));
        assertEquals(false, found.get("no"));
        assertEquals(-42, found.get("negative"));
        assertEquals(7L, found.get("small"));
        assertEquals(4_000_000_000L, found.get("uint32"));
        assertEquals(1L << 40, found.get("uint64"));
        assertEquals(new BigInteger("340282366920938463463374607431768211455"), found.get("uint128"));
        assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) found.get("bytes"));
        assertEquals(List.of("a", "b", List.of(1L)), found.get("list"));
        assertEquals(Map.of("names", Map.of("en", "Lagos")), found.get("nested"));
        assertEquals(70_000, ((String) found.get("long text")).length());
    }

    @Test
    void followsPointersNearAndFar() {
        // The second and third records point back to text the first wrote; the far one needs a
        // longer pointer, past 2 KB of data.
        IpDatabase db = IpDatabase.of(new MmdbWriter(24, 6, "Pointers")
            .insert("1.0.0.0/8", Map.of("org", "Shared Org", "pad", "p".repeat(3000)))
            .insert("2.0.0.0/8", Map.of("org", "Far Org"))
            .insert("3.0.0.0/8", Map.of("org", "Shared Org"))
            .insert("4.0.0.0/8", Map.of("org", "Far Org"))
            .build());
        assertEquals("Shared Org", db.lookup("3.3.3.3").orElseThrow().get("org"));
        assertEquals("Far Org", db.lookup("4.4.4.4").orElseThrow().get("org"));
        assertEquals("Shared Org", db.lookup("1.1.1.1").orElseThrow().get("org"));
    }

    @Test
    void opensAFileAndReadsTheCityRecord(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("GeoLite2-City.mmdb");
        Files.write(file, MmdbWriter.city());
        IpDatabase db = IpDatabase.open(file);
        IpDetails details = IpDetails.fromCity(db.lookup("41.58.10.10").orElseThrow());
        assertEquals(new IpDetails(0, null, "NG", "Lagos", "Lagos"), details);
        assertEquals("DE", IpDetails.fromCity(db.lookup("185.220.101.1").orElseThrow()).country(), "registered country when there's no country");
    }

    @Test
    void filesThatArentTheFormatSayWhatToDo() {
        IllegalArgumentException csv = assertThrows(IllegalArgumentException.class,
            () -> IpDatabase.of("network,autonomous_system_number\n41.58.0.0/16,29465\n".getBytes()));
        assertTrue(csv.getMessage().contains("Download the .mmdb file, not the CSV"), csv.getMessage());

        byte[] whole = MmdbWriter.asn();
        // The metadata kept, the search tree cut: the file says it's longer than it is.
        int markerAt = indexOf(whole, new byte[] {(byte) 0xAB, (byte) 0xCD, (byte) 0xEF, 'M'});
        byte[] cut = new byte[whole.length - markerAt + 20];
        System.arraycopy(whole, 0, cut, 0, 20);
        System.arraycopy(whole, markerAt, cut, 20, whole.length - markerAt);
        IllegalArgumentException shortened = assertThrows(IllegalArgumentException.class, () -> IpDatabase.of(cut));
        assertTrue(shortened.getMessage().contains("cut short"), shortened.getMessage());
    }

    @Test
    void aDamagedDataSectionIsAnErrorNamingTheFix() {
        byte[] bytes = MmdbWriter.asn();
        int markerAt = indexOf(bytes, new byte[] {(byte) 0xAB, (byte) 0xCD, (byte) 0xEF, 'M'});
        // Turn the data section into map controls claiming far more entries than there are.
        IpDatabase probe = IpDatabase.of(bytes);
        assertTrue(probe.lookup("41.58.0.1").isPresent());
        int dataStart = indexOf(bytes, "autonomous".getBytes()) - 2;
        Arrays.fill(bytes, dataStart, markerAt, (byte) 0xFF);
        IpDatabase damaged = IpDatabase.of(bytes);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> damaged.lookup("41.58.0.1"));
        assertTrue(e.getMessage().contains("Download it again"), e.getMessage());
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        throw new AssertionError("not found");
    }
}
