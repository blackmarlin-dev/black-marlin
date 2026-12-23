package dev.blackmarlin.network;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An IP database file in MaxMind's format ({@code .mmdb}), such as GeoLite2 ASN, City or Country,
 * or DB-IP's Lite files. The file is mapped into memory, not read into the heap, and lookups are
 * safe from any number of threads.
 *
 * <pre>{@code
 * IpDatabase asn = IpDatabase.open(Path.of("data/GeoLite2-ASN.mmdb"));
 * asn.lookup("41.58.0.1"); // {autonomous_system_number=29465, autonomous_system_organization=MTN NIGERIA ...}
 * }</pre>
 *
 * <p>Records come back as maps, lists, strings, numbers ({@code Long}, {@code BigInteger} for the
 * widest, {@code Integer}, {@code Double}, {@code Float}), booleans and byte arrays, as the file
 * stores them.
 */
public final class IpDatabase {

    private static final byte[] METADATA_MARKER = {(byte) 0xAB, (byte) 0xCD, (byte) 0xEF, 'M', 'a', 'x', 'M', 'i', 'n', 'd', '.',
        'c', 'o', 'm'};
    private static final int METADATA_SEARCH = 128 * 1024;
    private static final int MAX_DEPTH = 64;

    private final ByteBuffer buffer;
    private final String name;
    private final int nodeCount;
    private final int recordSize;
    private final int ipVersion;
    private final int dataStart;
    private final int ipv4Start;
    private final String type;
    private final Instant built;

    private IpDatabase(ByteBuffer buffer, String name) {
        this.buffer = buffer;
        this.name = name;
        int metadataStart = findMetadata(buffer);
        if (metadataStart < 0) {
            throw new IllegalArgumentException(name + " isn't an IP database in MaxMind's format (.mmdb): it has no metadata."
                + " Download the .mmdb file, not the CSV.");
        }
        Map<?, ?> metadata;
        try {
            if (!(new Decoder(metadataStart, metadataStart).read(0) instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("metadata isn't a map");
            }
            metadata = m;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(name + " has unreadable metadata, so it may be cut short. Download it again: "
                + e.getMessage(), e);
        }
        long nodes = number(metadata, "node_count");
        this.recordSize = (int) number(metadata, "record_size");
        this.ipVersion = (int) number(metadata, "ip_version");
        if (recordSize != 24 && recordSize != 28 && recordSize != 32) {
            throw new IllegalArgumentException(name + " has records of " + recordSize + " bits; Marlin reads 24, 28 and 32."
                + " Use a MaxMind-format file such as GeoLite2.");
        }
        if (ipVersion != 4 && ipVersion != 6) {
            throw new IllegalArgumentException(name + " says it's for IP version " + ipVersion + ", which isn't 4 or 6.");
        }
        long treeSize = nodes * recordSize * 2 / 8;
        if (nodes <= 0 || treeSize + 16 > metadataStart) {
            throw new IllegalArgumentException(name + " is shorter than its search tree, so it may be cut short. Download it again.");
        }
        this.nodeCount = (int) nodes;
        this.dataStart = (int) treeSize + 16;
        this.type = metadata.get("database_type") instanceof String s ? s : "";
        this.built = metadata.get("build_epoch") instanceof Number n ? Instant.ofEpochSecond(n.longValue()) : null;
        int node = 0;
        if (ipVersion == 6) {
            // IPv4 addresses live under ::/96 in an IPv6 tree.
            for (int i = 0; i < 96 && node < nodeCount; i++) {
                node = (int) Math.min(record(node, 0), Integer.MAX_VALUE);
            }
        }
        this.ipv4Start = node;
    }

    /**
     * Opens a database file.
     *
     * @param file the {@code .mmdb} file
     * @return the database
     * @throws IOException when the file can't be read
     * @throws IllegalArgumentException when it isn't in MaxMind's format
     */
    public static IpDatabase open(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            if (channel.size() > Integer.MAX_VALUE) {
                throw new IOException(file + " is over 2 GB; IP database files are far smaller. Check the path.");
            }
            return new IpDatabase(channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()), file.toString());
        }
    }

    /** A database from bytes already in memory, such as in tests. */
    public static IpDatabase of(byte[] bytes) {
        return new IpDatabase(ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer(), "the database");
    }

    /** What the file says it holds, such as {@code GeoLite2-ASN}. */
    public String type() {
        return type;
    }

    /** When the file was built, or empty when it doesn't say. */
    public Optional<Instant> built() {
        return Optional.ofNullable(built);
    }

    /**
     * The record for an address.
     *
     * @param ip an IPv4 or IPv6 address, such as {@code 41.58.0.1}; never a host name
     * @return the record, or empty when the file has none for it, or it isn't an address
     * @throws IllegalStateException when the file is damaged where the address leads
     */
    public Optional<Map<String, Object>> lookup(String ip) {
        byte[] address;
        try {
            address = InetAddress.ofLiteral(ip).getAddress();
        } catch (IllegalArgumentException | NullPointerException e) {
            return Optional.empty();
        }
        if (address.length == 16 && ipVersion == 4) {
            return Optional.empty();
        }
        try {
            long node = address.length == 4 ? ipv4Start : 0;
            int bits = address.length * 8;
            for (int i = 0; i < bits && node < nodeCount; i++) {
                int bit = (address[i >> 3] >>> (7 - (i & 7))) & 1;
                node = record((int) node, bit);
            }
            if (node <= nodeCount) {
                return Optional.empty();
            }
            long offset = node - nodeCount - 16;
            if (offset < 0 || dataStart + offset >= buffer.limit()) {
                throw new IllegalStateException("a record points outside the file");
            }
            if (!(new Decoder(dataStart, (int) (dataStart + offset)).read(0) instanceof Map<?, ?> found)) {
                return Optional.empty();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> record = (Map<String, Object>) found;
            return Optional.of(record);
        } catch (IndexOutOfBoundsException | ClassCastException e) {
            throw new IllegalStateException(name + " is damaged where " + ip + " leads. Download it again.", e);
        } catch (IllegalStateException e) {
            throw new IllegalStateException(name + " is damaged where " + ip + " leads (" + e.getMessage() + "). Download it again.", e);
        }
    }

    private long record(int node, int bit) {
        int offset = node * (recordSize * 2 / 8);
        return switch (recordSize) {
            case 24 -> u24(offset + bit * 3);
            case 28 -> bit == 0
                ? ((long) (buffer.get(offset + 3) & 0xF0) << 20) | u24(offset)
                : ((long) (buffer.get(offset + 3) & 0x0F) << 24) | u24(offset + 4);
            default -> u32(offset + bit * 4);
        };
    }

    private long u24(int at) {
        return ((buffer.get(at) & 0xFFL) << 16) | ((buffer.get(at + 1) & 0xFFL) << 8) | (buffer.get(at + 2) & 0xFFL);
    }

    private long u32(int at) {
        return ((buffer.get(at) & 0xFFL) << 24) | u24(at + 1);
    }

    private static int findMetadata(ByteBuffer buffer) {
        int end = buffer.limit();
        int stop = Math.max(0, end - METADATA_SEARCH - METADATA_MARKER.length);
        for (int i = end - METADATA_MARKER.length; i >= stop; i--) {
            boolean match = true;
            for (int j = 0; j < METADATA_MARKER.length && match; j++) {
                match = buffer.get(i + j) == METADATA_MARKER[j];
            }
            if (match) {
                return i + METADATA_MARKER.length;
            }
        }
        return -1;
    }

    private long number(Map<?, ?> metadata, String key) {
        if (!(metadata.get(key) instanceof Number n)) {
            throw new IllegalArgumentException(name + " doesn't say its " + key + ", so it isn't a MaxMind-format file.");
        }
        return n.longValue();
    }

    /** Reads values from the data section (or the metadata), following MaxMind DB format 2. */
    private final class Decoder {

        private final int base;
        private int pos;

        Decoder(int base, int pos) {
            this.base = base;
            this.pos = pos;
        }

        Object read(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalStateException("values nest too deep");
            }
            int control = u8();
            int type = control >>> 5;
            if (type == 1) {
                int target = base + pointer(control);
                int saved = pos;
                pos = target;
                if ((buffer.get(pos) & 0xFF) >>> 5 == 1) {
                    throw new IllegalStateException("a pointer points to a pointer");
                }
                Object value = read(depth + 1);
                pos = saved;
                return value;
            }
            if (type == 0) {
                type = 7 + u8();
            }
            int size = control & 0x1F;
            if (size >= 29) {
                size = switch (size) {
                    case 29 -> 29 + u8();
                    case 30 -> 285 + (int) uint(2);
                    default -> 65821 + (int) uint(3);
                };
            }
            return switch (type) {
                case 2 -> {
                    byte[] bytes = bytes(size);
                    yield new String(bytes, StandardCharsets.UTF_8);
                }
                case 3 -> {
                    expect(size, 8, "double");
                    yield Double.longBitsToDouble(uint(8));
                }
                case 4 -> bytes(size);
                case 5, 6 -> {
                    atMost(size, type == 5 ? 2 : 4, "unsigned number");
                    yield uint(size);
                }
                case 7 -> {
                    Map<String, Object> map = new LinkedHashMap<>(Math.min(size, 64) * 2);
                    for (int i = 0; i < size; i++) {
                        if (!(read(depth + 1) instanceof String key)) {
                            throw new IllegalStateException("a map key isn't text");
                        }
                        map.put(key, read(depth + 1));
                    }
                    yield map;
                }
                case 8 -> {
                    atMost(size, 4, "int32");
                    // Shorter values are positive; four bytes carry the sign.
                    yield (int) uint(size);
                }
                case 9, 10 -> {
                    atMost(size, type == 9 ? 8 : 16, "unsigned number");
                    byte[] bytes = bytes(size);
                    BigInteger value = new BigInteger(1, bytes);
                    yield value.bitLength() < 64 ? (Object) value.longValue() : value;
                }
                case 11 -> {
                    List<Object> list = new ArrayList<>(Math.min(size, 64));
                    for (int i = 0; i < size; i++) {
                        list.add(read(depth + 1));
                    }
                    yield list;
                }
                case 14 -> {
                    atMost(size, 1, "boolean");
                    yield size == 1;
                }
                case 15 -> {
                    expect(size, 4, "float");
                    yield Float.intBitsToFloat((int) uint(4));
                }
                default -> throw new IllegalStateException("unknown data type " + type);
            };
        }

        private int pointer(int control) {
            int size = (control >>> 3) & 0x3;
            int high = control & 0x7;
            return switch (size) {
                case 0 -> (high << 8) | u8();
                case 1 -> ((high << 16) | (int) uint(2)) + 2048;
                case 2 -> ((high << 24) | (int) uint(3)) + 526336;
                default -> {
                    long value = uint(4);
                    if (value > Integer.MAX_VALUE) {
                        throw new IllegalStateException("a pointer points outside the file");
                    }
                    yield (int) value;
                }
            };
        }

        private void expect(int size, int wanted, String what) {
            if (size != wanted) {
                throw new IllegalStateException("a " + what + " has " + size + " bytes, not " + wanted);
            }
        }

        private void atMost(int size, int most, String what) {
            if (size > most) {
                throw new IllegalStateException("a " + what + " has " + size + " bytes, over " + most);
            }
        }

        private int u8() {
            return buffer.get(pos++) & 0xFF;
        }

        private long uint(int size) {
            long value = 0;
            for (int i = 0; i < size; i++) {
                value = (value << 8) | u8();
            }
            return value;
        }

        private byte[] bytes(int size) {
            if (pos + size > buffer.limit()) {
                throw new IllegalStateException("a value runs past the end of the file");
            }
            byte[] bytes = new byte[size];
            buffer.get(pos, bytes);
            pos += size;
            return bytes;
        }
    }
}
