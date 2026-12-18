package dev.blackmarlin.mail;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns an email's HTML into its plain-text version: paragraphs and line breaks kept, list items
 * as {@code - }, links as {@code text (url)}, images as their alt text, and head, style and script
 * left out. Mail clients that don't show HTML, and spam filters, read this part.
 */
public final class HtmlText {

    private static final Set<String> SKIPPED = Set.of("head", "style", "script", "title", "template");
    private static final Set<String> PARAGRAPHS = Set.of("p", "h1", "h2", "h3", "h4", "h5", "h6", "table", "ul", "ol", "blockquote",
        "hr", "pre", "dl");
    private static final Set<String> LINES = Set.of("div", "tr", "section", "header", "footer", "article", "main", "aside", "nav",
        "center", "dt", "dd", "address", "figure", "figcaption", "tbody", "thead", "tfoot", "body", "html");
    private static final Map<String, String> ENTITIES = Map.ofEntries(Map.entry("amp", "&"), Map.entry("lt", "<"),
        Map.entry("gt", ">"), Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("nbsp", " "), Map.entry("copy", "©"),
        Map.entry("reg", "®"), Map.entry("trade", "™"), Map.entry("mdash", "—"), Map.entry("ndash", "–"), Map.entry("hellip", "…"),
        Map.entry("lsquo", "‘"), Map.entry("rsquo", "’"), Map.entry("ldquo", "“"), Map.entry("rdquo", "”"), Map.entry("bull", "•"),
        Map.entry("middot", "·"), Map.entry("euro", "€"), Map.entry("pound", "£"), Map.entry("yen", "¥"), Map.entry("cent", "¢"),
        Map.entry("times", "×"), Map.entry("zwnj", ""), Map.entry("zwj", ""), Map.entry("shy", ""));
    /** Stand-ins for the breaks tags make, so the HTML's own whitespace can be collapsed first. */
    private static final char LINE = '\u0001';
    private static final char PARAGRAPH = '\u0002';

    private HtmlText() {
    }

    /** The plain text of {@code html}. */
    public static String of(String html) {
        StringBuilder out = new StringBuilder();
        Deque<Integer> linkStarts = new ArrayDeque<>();
        Deque<String> hrefs = new ArrayDeque<>();
        int i = 0;
        int n = html.length();
        while (i < n) {
            char c = html.charAt(i);
            if (c != '<') {
                int end = html.indexOf('<', i);
                if (end < 0) {
                    end = n;
                }
                text(out, decode(html.substring(i, end)));
                i = end;
                continue;
            }
            if (html.startsWith("<!--", i)) {
                int end = html.indexOf("-->", i + 4);
                i = end < 0 ? n : end + 3;
                continue;
            }
            int end = tagEnd(html, i + 1);
            if (end < 0) {
                text(out, decode(html.substring(i)));
                break;
            }
            String tag = html.substring(i + 1, end);
            i = end + 1;
            boolean closing = tag.startsWith("/");
            String name = name(closing ? tag.substring(1) : tag);
            if (name.isEmpty() || tag.startsWith("!") || tag.startsWith("?")) {
                continue;
            }
            if (!closing && SKIPPED.contains(name) && !tag.endsWith("/")) {
                int close = html.toLowerCase(Locale.ROOT).indexOf("</" + name, i);
                if (close < 0) {
                    break;
                }
                int closeEnd = html.indexOf('>', close);
                i = closeEnd < 0 ? n : closeEnd + 1;
                continue;
            }
            switch (name) {
                case "br" -> out.append(LINE);
                case "li" -> out.append(closing ? String.valueOf(LINE) : LINE + "- ");
                case "td", "th" -> {
                    if (closing) {
                        out.append(' ');
                    }
                }
                case "img" -> {
                    String alt = attribute(tag, "alt");
                    if (alt != null && !alt.isBlank()) {
                        text(out, alt);
                    }
                }
                case "a" -> {
                    if (!closing) {
                        String href = attribute(tag, "href");
                        hrefs.push(href == null ? "" : href.strip());
                        linkStarts.push(out.length());
                    } else if (!hrefs.isEmpty()) {
                        link(out, linkStarts.pop(), hrefs.pop());
                    }
                }
                default -> {
                    if (PARAGRAPHS.contains(name)) {
                        out.append(PARAGRAPH);
                    } else if (LINES.contains(name)) {
                        out.append(LINE);
                    }
                }
            }
        }
        return tidy(out);
    }

    /** Decodes HTML character references such as {@code &amp;}, {@code &#39;} and {@code &#x1F600;}. */
    public static String decode(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            int semi = c == '&' ? text.indexOf(';', i) : -1;
            if (semi > i + 1 && semi - i <= 12) {
                String ref = text.substring(i + 1, semi);
                String value = null;
                try {
                    if (ref.startsWith("#x") || ref.startsWith("#X")) {
                        value = Character.toString(Integer.parseInt(ref.substring(2), 16));
                    } else if (ref.startsWith("#")) {
                        value = Character.toString(Integer.parseInt(ref.substring(1)));
                    } else {
                        value = ENTITIES.get(ref);
                    }
                } catch (IllegalArgumentException e) {
                    value = null;
                }
                if (value != null) {
                    out.append(value);
                    i = semi + 1;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static void text(StringBuilder out, String text) {
        for (int k = 0; k < text.length(); k++) {
            char c = text.charAt(k);
            if (c == '\u00a0') {
                out.append(' ');
            } else if (Character.isWhitespace(c)) {
                if (out.isEmpty() || !Character.isWhitespace(out.charAt(out.length() - 1))) {
                    out.append(' ');
                }
            } else {
                out.append(c);
            }
        }
    }

    /** Ends a link: its text, then its address in brackets when the text doesn't already say it. */
    private static void link(StringBuilder out, int start, String href) {
        String label = out.substring(start).replace(LINE, ' ').replace(PARAGRAPH, ' ').strip();
        if (href.isBlank() || href.startsWith("#") || href.startsWith("javascript:")) {
            return;
        }
        String shown = href.startsWith("mailto:") ? href.substring("mailto:".length()) : href;
        if (label.isEmpty()) {
            out.append(shown);
        } else if (!label.equals(shown) && !label.equals(href) && !strip(label).equals(strip(shown))) {
            out.append(" (").append(shown).append(')');
        }
    }

    /** A URL without its scheme and trailing slash, so "example.com" matches "https://example.com/". */
    private static String strip(String url) {
        String s = url.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "");
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String tidy(StringBuilder raw) {
        StringBuilder out = new StringBuilder(raw.length());
        int newlines = 0;
        boolean started = false;
        int k = 0;
        while (k < raw.length()) {
            char c = raw.charAt(k);
            if (c == LINE || c == PARAGRAPH) {
                int want = c == PARAGRAPH ? 2 : 1;
                if (started && newlines < want) {
                    trimLineEnd(out);
                    out.append("\n".repeat(want - newlines));
                    newlines = want;
                }
                k++;
                continue;
            }
            if (c == ' ' && (newlines > 0 || !started)) {
                k++;
                continue;
            }
            out.append(c);
            started = true;
            newlines = 0;
            k++;
        }
        trimLineEnd(out);
        return out.toString().strip();
    }

    private static void trimLineEnd(StringBuilder out) {
        while (!out.isEmpty() && out.charAt(out.length() - 1) == ' ') {
            out.setLength(out.length() - 1);
        }
    }

    /** The index of the {@code >} that ends a tag starting at {@code from}, skipping quoted values. */
    private static int tagEnd(String html, int from) {
        char quote = 0;
        for (int k = from; k < html.length(); k++) {
            char c = html.charAt(k);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return k;
            }
        }
        return -1;
    }

    private static String name(String tag) {
        int k = 0;
        while (k < tag.length() && (Character.isLetterOrDigit(tag.charAt(k)) || tag.charAt(k) == '-')) {
            k++;
        }
        return tag.substring(0, k).toLowerCase(Locale.ROOT);
    }

    /** An attribute's decoded value, or null. */
    static String attribute(String tag, String name) {
        var m = java.util.regex.Pattern.compile("(?i)(?:^|\\s)" + name + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))").matcher(tag);
        if (!m.find()) {
            return null;
        }
        String value = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        return decode(value);
    }
}
