package dev.blackmarlin.network;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes small IP database files in MaxMind's format (DB format 2) for tests, so the reader is
 * tested against files built here rather than downloaded ones. Networks mustn't overlap. Repeated
 * strings in the data section are written once and pointed to, as real files do.
 */
final class MmdbWriter {

    private static final byte[] MARKER = {(byte) 0xAB, (byte) 0xCD, (byte) 0xEF, 'M', 'a', 'x', 'M', 'i', 'n', 'd', '.', 'c', 'o', 'm'};

    private static final class Node {
        final Node[] child = new Node[2];
        final Integer[] data = new Integer[2];
    }

    private final int recordSize;
    private final int ipVersion;
    private final String type;
    private final Node root = new Node();
    private final ByteArrayOutputStream data = new ByteArrayOutputStream();
    private final Map<String, Integer> strings = new HashMap<>();

    MmdbWriter(int recordSize, int ipVersion, String type) {
        this.recordSize = recordSize;
        this.ipVersion = ipVersion;
        this.type = type;
    }

    /** Adds a network, such as {@code 41.58.0.0/16}, with its record. */
    MmdbWriter insert(String cidr, Map<String, Object> record) {
        String[] parts = cidr.split("/");
        byte[] address = InetAddress.ofLiteral(parts[0]).getAddress();
        int prefix = Integer.parseInt(parts[1]);
        int skip = 0;
        if (address.length == 4 && ipVersion == 6) {
            skip = 96;
        }
        int offset = data.size();
        value(data, record, true);
        Node node = root;
        int bits = skip + prefix;
        for (int i = 0; i < bits; i++) {
            int bit = i < skip ? 0 : (address[(i - skip) >> 3] >>> (7 - ((i - skip) & 7))) & 1;
            if (i == bits - 1) {
                node.data[bit] = offset;
            } else {
                if (node.child[bit] == null) {
                    node.child[bit] = new Node();
                }
                node = node.child[bit];
            }
        }
        return this;
    }

    byte[] build() {
        List<Node> nodes = new ArrayList<>();
        Map<Node, Integer> index = new IdentityHashMap<>();
        Deque<Node> queue = new ArrayDeque<>(List.of(root));
        while (!queue.isEmpty()) {
            Node n = queue.removeFirst();
            index.put(n, nodes.size());
            nodes.add(n);
            for (Node c : n.child) {
                if (c != null) {
                    queue.addLast(c);
                }
            }
        }
        int count = nodes.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Node n : nodes) {
            long[] rec = new long[2];
            for (int b = 0; b < 2; b++) {
                rec[b] = n.child[b] != null ? index.get(n.child[b]) : n.data[b] != null ? count + 16L + n.data[b] : count;
            }
            switch (recordSize) {
                case 24 -> {
                    write(out, rec[0], 3);
                    write(out, rec[1], 3);
                }
                case 28 -> {
                    write(out, rec[0] & 0xFFFFFF, 3);
                    out.write((int) (((rec[0] >> 24) & 0x0F) << 4 | ((rec[1] >> 24) & 0x0F)));
                    write(out, rec[1] & 0xFFFFFF, 3);
                }
                default -> {
                    write(out, rec[0], 4);
                    write(out, rec[1], 4);
                }
            }
        }
        out.writeBytes(new byte[16]);
        out.writeBytes(data.toByteArray());
        out.writeBytes(MARKER);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("node_count", (long) count);
        metadata.put("record_size", (long) recordSize);
        metadata.put("ip_version", (long) ipVersion);
        metadata.put("database_type", type);
        metadata.put("languages", List.of("en"));
        metadata.put("binary_format_major_version", 2L);
        metadata.put("binary_format_minor_version", 0L);
        metadata.put("build_epoch", 1_766_448_000L);
        metadata.put("description", Map.of("en", "Test " + type));
        value(out, metadata, false);
        return out.toByteArray();
    }

    private void value(ByteArrayOutputStream out, Object value, boolean pointers) {
        switch (value) {
            case String s -> {
                Integer known = pointers ? strings.get(s) : null;
                if (known != null) {
                    pointer(out, known);
                    return;
                }
                if (pointers) {
                    strings.put(s, out.size());
                }
                byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
                control(out, 2, bytes.length);
                out.writeBytes(bytes);
            }
            case Map<?, ?> m -> {
                control(out, 7, m.size());
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    value(out, e.getKey(), pointers);
                    value(out, e.getValue(), pointers);
                }
            }
            case List<?> l -> {
                control(out, 11, l.size());
                for (Object o : l) {
                    value(out, o, pointers);
                }
            }
            case Boolean b -> control(out, 14, b ? 1 : 0);
            case Double d -> {
                control(out, 3, 8);
                out.writeBytes(ByteBuffer.allocate(8).putDouble(d).array());
            }
            case Float f -> {
                control(out, 15, 4);
                out.writeBytes(ByteBuffer.allocate(4).putFloat(f).array());
            }
            case Integer i -> {
                control(out, 8, 4);
                write(out, i & 0xFFFFFFFFL, 4);
            }
            case Long l -> {
                int size = 0;
                for (long v = l; v != 0; v >>>= 8) {
                    size++;
                }
                control(out, size <= 2 ? 5 : size <= 4 ? 6 : 9, size);
                write(out, l, size);
            }
            case BigInteger big -> {
                byte[] bytes = big.toByteArray();
                int start = bytes.length > 1 && bytes[0] == 0 ? 1 : 0;
                control(out, 10, bytes.length - start);
                out.write(bytes, start, bytes.length - start);
            }
            case byte[] bytes -> {
                control(out, 4, bytes.length);
                out.writeBytes(bytes);
            }
            default -> throw new IllegalArgumentException("can't write " + value.getClass());
        }
    }

    private static void control(ByteArrayOutputStream out, int type, int size) {
        int first = type <= 7 ? type << 5 : 0;
        byte[] extra;
        if (size < 29) {
            first |= size;
            extra = new byte[0];
        } else if (size < 285) {
            first |= 29;
            extra = new byte[] {(byte) (size - 29)};
        } else if (size < 65821) {
            first |= 30;
            int v = size - 285;
            extra = new byte[] {(byte) (v >> 8), (byte) v};
        } else {
            first |= 31;
            int v = size - 65821;
            extra = new byte[] {(byte) (v >> 16), (byte) (v >> 8), (byte) v};
        }
        out.write(first);
        if (type > 7) {
            out.write(type - 7);
        }
        out.writeBytes(extra);
    }

    private static void pointer(ByteArrayOutputStream out, int p) {
        if (p < 2048) {
            out.write(0x20 | ((p >> 8) & 0x7));
            out.write(p & 0xFF);
        } else if (p < 2048 + (1 << 19)) {
            int q = p - 2048;
            out.write(0x20 | (1 << 3) | ((q >> 16) & 0x7));
            write(out, q & 0xFFFF, 2);
        } else {
            int q = p - 526336;
            out.write(0x20 | (2 << 3) | ((q >> 24) & 0x7));
            write(out, q & 0xFFFFFF, 3);
        }
    }

    private static void write(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = bytes - 1; i >= 0; i--) {
            out.write((int) (value >>> (8 * i)) & 0xFF);
        }
    }

    // ------------------------------------------------------------------ files for the tests

    /** An ASN file: MTN's and Tor-ish ranges. */
    static byte[] asn() {
        return new MmdbWriter(24, 6, "GeoLite2-ASN")
            .insert("41.58.0.0/16", Map.of("autonomous_system_number", 29465L, "autonomous_system_organization", "MTN NIGERIA"))
            .insert("185.220.101.0/24", Map.of("autonomous_system_number", 208294L, "autonomous_system_organization", "Relayon"))
            .insert("2c0f:f4c0::/32", Map.of("autonomous_system_number", 29465L, "autonomous_system_organization", "MTN NIGERIA"))
            .build();
    }

    /** A city file: Lagos for MTN's range, a country only for the other. */
    static byte[] city() {
        Map<String, Object> lagos = new LinkedHashMap<>();
        lagos.put("city", Map.of("names", Map.of("en", "Lagos", "fr", "Lagos")));
        lagos.put("country", Map.of("iso_code", "NG", "names", Map.of("en", "Nigeria")));
        lagos.put("location", Map.of("latitude", 6.4474, "longitude", 3.3903, "accuracy_radius", 100L));
        lagos.put("subdivisions", List.of(Map.of("iso_code", "LA", "names", Map.of("en", "Lagos"))));
        return new MmdbWriter(28, 6, "GeoLite2-City")
            .insert("41.58.0.0/16", lagos)
            .insert("185.220.101.0/24", Map.of("registered_country", Map.of("iso_code", "DE")))
            .build();
    }
}
