package dev.blackmarlin.data;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

/**
 * Made-up but believable values for {@code marlin seed}, chosen from a column's name and type with
 * a seeded {@link Random}, so the same seed gives the same rows. Addresses use reserved names
 * (example.com, 555-01xx phone numbers, 192.0.2.x), so nothing points at a real person or host.
 */
final class SeedValues {

    private static final List<String> FIRST = List.of("Ada", "Amara", "Bola", "Chen", "Chidi", "Diego", "Elif", "Emeka", "Fatima",
        "Grace", "Hana", "Ibrahim", "Ines", "Jonas", "Kofi", "Lena", "Leila", "Mateo", "Mei", "Musa", "Nadia", "Noah", "Olu",
        "Priya", "Ravi", "Sara", "Sipho", "Tomas", "Yara", "Zainab");
    private static final List<String> LAST = List.of("Adeyemi", "Okafor", "Bello", "Nwosu", "Garcia", "Silva", "Kim", "Nakamura",
        "Novak", "Schmidt", "Rossi", "Dubois", "Ivanova", "Haddad", "Mensah", "Patel", "Singh", "Cohen", "Larsen", "Murphy",
        "Ortiz", "Yilmaz", "Wang", "Khan", "Ali", "Moreau", "Costa", "Eze", "Banda", "Taylor");
    private static final List<String> CITIES = List.of("Lagos", "Abuja", "Nairobi", "Accra", "Cairo", "Lisbon", "Berlin", "Toronto",
        "Austin", "Lima", "Osaka", "Seoul", "Mumbai", "Dubai", "Oslo", "Dublin", "Madrid", "Cape Town", "Sydney", "Montreal");
    private static final List<String> COUNTRIES = List.of("Nigeria", "Kenya", "Ghana", "Egypt", "Portugal", "Germany", "Canada",
        "United States", "Peru", "Japan", "South Korea", "India", "Norway", "Ireland", "Spain", "South Africa", "Australia");
    private static final List<String> COUNTRY_CODES = List.of("NG", "KE", "GH", "EG", "PT", "DE", "CA", "US", "PE", "JP", "KR",
        "IN", "NO", "IE", "ES", "ZA", "AU");
    private static final List<String> CURRENCIES = List.of("USD", "EUR", "GBP", "NGN", "KES", "JPY", "CAD", "INR");
    private static final List<String> STREETS = List.of("Marina Road", "Adeola Odeku Street", "King Street", "Harbour Way",
        "Station Road", "Elm Avenue", "Mill Lane", "Park Crescent", "Bridge Street", "Garden Close");
    private static final List<String> COMPANIES = List.of("Northwind", "Bluefin Labs", "Kola Foods", "Atlas Freight", "Sunrise Health",
        "Greenleaf", "Copperline", "Harbor & Co", "Baobab Systems", "Lumen Works");
    private static final List<String> ADJECTIVES = List.of("Classic", "Compact", "Everyday", "Premium", "Light", "Sturdy", "Smart",
        "Quiet", "Bright", "Simple", "Rapid", "Gentle");
    private static final List<String> NOUNS = List.of("Backpack", "Lamp", "Kettle", "Notebook", "Chair", "Jacket", "Speaker", "Bottle",
        "Desk", "Blender", "Headset", "Umbrella", "Mug", "Planner");
    private static final List<String> WORDS = List.of("order", "delivery", "team", "report", "update", "customer", "invoice", "plan",
        "review", "project", "payment", "account", "meeting", "draft", "release", "budget", "schedule", "note", "request", "summary",
        "shipment", "feedback", "quarter", "launch", "support", "inventory", "contract", "event");
    private static final List<String> STATES = List.of("active", "pending", "closed", "draft", "archived");
    private static final List<String> ZONES = List.of("Africa/Lagos", "Europe/London", "America/New_York", "Asia/Tokyo", "Europe/Berlin");

    private final Random random;
    private final OffsetDateTime now;

    SeedValues(Random random, OffsetDateTime now) {
        this.random = random;
        this.now = now;
    }

    Random random() {
        return random;
    }

    <T> T pick(List<T> values) {
        return values.get(random.nextInt(values.size()));
    }

    UUID uuid() {
        long high = (random.nextLong() & 0xffffffffffff0fffL) | 0x0000000000004000L;
        long low = (random.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L;
        return new UUID(high, low);
    }

    /** A person, used for the name, email and username columns of one row. */
    record Person(String first, String last) {
    }

    Person person() {
        return new Person(pick(FIRST), pick(LAST));
    }

    /**
     * Text for a column, from what its name says it holds.
     *
     * @param name   the column, such as {@code customer_email}
     * @param max    the column's length, or 0 when it has none
     * @param person the row's person, so name and email agree
     * @param row    the row's number, which keeps emails and codes apart
     */
    String text(String name, int max, Person person, int row) {
        String n = name.toLowerCase(Locale.ROOT);
        String value;
        if (has(n, "email")) {
            value = ascii(person.first() + "." + person.last()) + (row + 1) + "@example.com";
        } else if (n.equals("first_name") || n.equals("given_name") || n.equals("firstname")) {
            value = person.first();
        } else if (n.equals("last_name") || n.equals("family_name") || n.equals("surname") || n.equals("lastname")) {
            value = person.last();
        } else if (has(n, "username") || has(n, "handle") || has(n, "login")) {
            value = ascii(person.first() + person.last()) + (row + 1);
        } else if (has(n, "company") || has(n, "organisation") || has(n, "organization") || has(n, "vendor") || has(n, "supplier")) {
            value = pick(COMPANIES);
        } else if (n.equals("name") || n.endsWith("_name") || has(n, "full_name") || has(n, "author") || has(n, "owner")
            || has(n, "contact")) {
            value = person.first() + " " + person.last();
        } else if (has(n, "phone") || has(n, "mobile") || word(n, "tel")) {
            value = "+1 555 01" + String.format(Locale.ROOT, "%02d", random.nextInt(100));
        } else if (has(n, "city") || has(n, "town")) {
            value = pick(CITIES);
        } else if (has(n, "country")) {
            value = max > 0 && max <= 3 ? pick(COUNTRY_CODES) : pick(COUNTRIES);
        } else if (has(n, "currency")) {
            value = pick(CURRENCIES);
        } else if (has(n, "street") || has(n, "address")) {
            value = (1 + random.nextInt(240)) + " " + pick(STREETS);
        } else if (has(n, "zip") || has(n, "postal") || has(n, "postcode")) {
            value = String.format(Locale.ROOT, "%05d", random.nextInt(100_000));
        } else if (has(n, "url") || has(n, "website") || has(n, "link") || has(n, "avatar") || has(n, "image") || has(n, "photo")) {
            value = "https://example.com/" + slug(2) + "-" + (row + 1);
        } else if (has(n, "slug")) {
            value = slug(3) + "-" + (row + 1);
        } else if (has(n, "sku") || has(n, "code") || has(n, "reference") || n.equals("ref") || has(n, "number")) {
            value = code(n) + "-" + String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        } else if (has(n, "title") || has(n, "subject") || has(n, "headline") || has(n, "product") || has(n, "label")) {
            value = has(n, "product") ? pick(ADJECTIVES) + " " + pick(NOUNS) : sentence(2 + random.nextInt(3), false);
        } else if (has(n, "description") || has(n, "body") || has(n, "text") || has(n, "note") || has(n, "comment")
            || has(n, "bio") || has(n, "summary") || has(n, "content") || has(n, "message") || has(n, "details")) {
            value = sentence(8 + random.nextInt(10), true) + " " + sentence(6 + random.nextInt(8), true);
        } else if (has(n, "status") || has(n, "state")) {
            value = pick(STATES);
        } else if (has(n, "zone")) {
            value = pick(ZONES);
        } else if (has(n, "locale") || has(n, "language")) {
            value = pick(List.of("en-US", "en-GB", "fr-FR", "pt-BR", "ja-JP", "yo-NG"));
        } else if (has(n, "color") || has(n, "colour")) {
            value = String.format(Locale.ROOT, "#%06x", random.nextInt(0x1000000));
        } else if (word(n, "ip")) {
            value = "192.0.2." + (1 + random.nextInt(254));
        } else if (has(n, "password") || has(n, "hash") || has(n, "secret") || has(n, "token")) {
            value = "seed-not-a-secret-" + Long.toHexString(random.nextLong());
        } else if (has(n, "type") || has(n, "kind") || has(n, "category") || has(n, "tag")) {
            value = pick(WORDS);
        } else {
            value = sentence(2 + random.nextInt(2), false);
        }
        return max > 0 && value.length() > max ? value.substring(0, max) : value;
    }

    /** A whole number for a column, in the range its name suggests and its type holds. */
    long whole(String name, long maxValue) {
        String n = name.toLowerCase(Locale.ROOT);
        long value;
        if (has(n, "quantity") || has(n, "qty") || has(n, "count")) {
            value = 1 + random.nextInt(10);
        } else if (word(n, "age")) {
            value = 18 + random.nextInt(63);
        } else if (has(n, "year")) {
            value = 1990 + random.nextInt(37);
        } else if (has(n, "rating") || has(n, "stars") || has(n, "priority") || has(n, "level")) {
            value = 1 + random.nextInt(5);
        } else if (has(n, "percent")) {
            value = random.nextInt(101);
        } else if (has(n, "position") || has(n, "number") || has(n, "rank") || has(n, "order") || has(n, "sort")) {
            value = 1 + random.nextInt(50);
        } else if (has(n, "price") || has(n, "amount") || has(n, "total") || has(n, "cost") || has(n, "cents")) {
            value = 100 + random.nextInt(99_900);
        } else {
            value = 1 + random.nextInt(1000);
        }
        return Math.min(value, maxValue);
    }

    /** A decimal with this scale and precision; money-like for price, amount and total columns. */
    BigDecimal decimal(String name, int precision, int scale) {
        String n = name.toLowerCase(Locale.ROOT);
        double value = has(n, "rate") || has(n, "ratio") ? random.nextDouble() : 1 + random.nextDouble() * 999;
        BigDecimal d = BigDecimal.valueOf(value).setScale(Math.max(scale, 0), RoundingMode.HALF_UP);
        if (precision > 0 && d.precision() > precision) {
            // A column like numeric(4, 2) holds less than 1000.
            d = BigDecimal.valueOf(random.nextDouble()).setScale(Math.max(scale, 0), RoundingMode.HALF_UP);
        }
        return d;
    }

    double floating() {
        return Math.round(random.nextDouble() * 100_000) / 100.0;
    }

    boolean bool() {
        return random.nextBoolean();
    }

    /** A moment in the past year, or the past 80 years for birthdays. */
    OffsetDateTime moment(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (has(n, "birth") || n.equals("dob")) {
            return now.minusYears(18 + random.nextInt(62)).minusDays(random.nextInt(365));
        }
        if (has(n, "expires") || has(n, "due") || has(n, "until") || has(n, "ends")) {
            return now.plusDays(1 + random.nextInt(180)).minusSeconds(random.nextInt(86_400));
        }
        return now.minusDays(random.nextInt(365)).minusSeconds(random.nextInt(86_400));
    }

    LocalDate date(String name) {
        return moment(name).toLocalDate();
    }

    LocalDateTime localMoment(String name) {
        return moment(name).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    LocalTime time() {
        return LocalTime.of(random.nextInt(24), random.nextInt(4) * 15);
    }

    byte[] bytes() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        return b;
    }

    List<String> words(int n) {
        return java.util.stream.IntStream.range(0, n).mapToObj(i -> pick(WORDS)).distinct().toList();
    }

    String inet() {
        return "192.0.2." + (1 + random.nextInt(254));
    }

    private String sentence(int words, boolean full) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < words; i++) {
            String w = pick(WORDS);
            s.append(i == 0 ? Character.toUpperCase(w.charAt(0)) + w.substring(1) : w).append(i < words - 1 ? " " : "");
        }
        return full ? s + "." : s.toString();
    }

    private String slug(int words) {
        return String.join("-", java.util.stream.IntStream.range(0, words).mapToObj(i -> pick(WORDS)).toList());
    }

    private static String code(String column) {
        String letters = column.replaceAll("[^a-z]", "");
        return (letters.length() >= 3 ? letters.substring(0, 3) : "ref").toUpperCase(Locale.ROOT);
    }

    private static String ascii(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("[^A-Za-z.]", "").toLowerCase(Locale.ROOT);
    }

    private static boolean has(String column, String word) {
        return column.contains(word);
    }

    /** {@code ip} in {@code ip}, {@code client_ip} or {@code ip_address}, not in {@code shipping}. */
    private static boolean word(String column, String word) {
        return java.util.Arrays.asList(column.split("_")).contains(word);
    }
}
