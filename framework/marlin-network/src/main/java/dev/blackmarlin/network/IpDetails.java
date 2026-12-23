package dev.blackmarlin.network;

import java.util.List;
import java.util.Map;

/**
 * What the IP database files say about an address. Text is null and the ASN 0 when unknown.
 *
 * @param asn     the autonomous system number, from an ASN file
 * @param isp     the network's owner, such as {@code MTN NIGERIA Communication limited}, from an ASN file
 * @param country ISO 3166 alpha-2, such as {@code NG}, from a city or country file
 * @param region  the first subdivision's English name, such as {@code Lagos}, from a city file
 * @param city    the English name, from a city file
 */
public record IpDetails(long asn, String isp, String country, String region, String city) {

    /** Nothing known. */
    public static final IpDetails NONE = new IpDetails(0, null, null, null, null);

    /** Reads an ASN record (GeoLite2 ASN, DB-IP ASN Lite). */
    static IpDetails fromAsn(Map<String, Object> record) {
        long asn = record.get("autonomous_system_number") instanceof Number n ? n.longValue() : 0;
        return new IpDetails(asn, text(record.get("autonomous_system_organization")), null, null, null);
    }

    /** Reads a city or country record (GeoLite2 City or Country, DB-IP City or Country Lite). */
    static IpDetails fromCity(Map<String, Object> record) {
        String country = text(at(record, "country", "iso_code"));
        if (country == null) {
            country = text(at(record, "registered_country", "iso_code"));
        }
        String region = record.get("subdivisions") instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof Map<?, ?> first
            ? text(at(first, "names", "en")) : null;
        return new IpDetails(0, null, country, region, text(at(record, "city", "names", "en")));
    }

    /** These details, with what {@code other} knows where these don't. */
    IpDetails or(IpDetails other) {
        return new IpDetails(asn != 0 ? asn : other.asn, isp != null ? isp : other.isp, country != null ? country : other.country,
            region != null ? region : other.region, city != null ? city : other.city);
    }

    private static Object at(Map<?, ?> map, String... path) {
        Object value = map;
        for (String key : path) {
            if (!(value instanceof Map<?, ?> m)) {
                return null;
            }
            value = m.get(key);
        }
        return value;
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}
