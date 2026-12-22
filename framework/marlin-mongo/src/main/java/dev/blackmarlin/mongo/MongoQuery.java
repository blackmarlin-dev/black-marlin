package dev.blackmarlin.mongo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bson.Document;

/** Runtime binder for generated @Query filters and @Aggregate stages. */
public final class MongoQuery {
    private static final Pattern MARKER = Pattern.compile("__MARLIN_BIND_(\\d+)_A67F__");

    private MongoQuery() {}

    public static Document filter(String template, Object... parameters) {
        return bind(template, parameters);
    }

    public static List<Document> pipeline(List<String> stages, Object... parameters) {
        return stages.stream().map(stage -> bind(stage, parameters)).toList();
    }

    private static Document bind(String template, Object[] parameters) {
        StringBuilder safe = new StringBuilder();
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (quoted) {
                safe.append(ch);
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') quoted = false;
                continue;
            }
            if (ch == '"') {
                quoted = true;
                safe.append(ch);
            } else if (ch == '?' && i + 1 < template.length() && Character.isDigit(template.charAt(i + 1))) {
                int start = ++i;
                while (i + 1 < template.length() && Character.isDigit(template.charAt(i + 1))) i++;
                safe.append("\"__MARLIN_BIND_").append(template, start, i + 1).append("_A67F__\"");
            } else {
                safe.append(ch);
            }
        }
        Document parsed = Document.parse(safe.toString());
        return (Document) replace(parsed, parameters);
    }

    private static Object replace(Object value, Object[] parameters) {
        if (value instanceof Document document) {
            Document result = new Document();
            document.forEach((key, nested) -> result.put(key, replace(nested, parameters)));
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            list.forEach(nested -> result.add(replace(nested, parameters)));
            return result;
        }
        if (value instanceof String text) {
            Matcher matcher = MARKER.matcher(text);
            if (matcher.matches()) {
                int index = Integer.parseInt(matcher.group(1));
                if (index >= parameters.length) throw new IllegalArgumentException("MongoDB query parameter ?" + index
                    + " has no method argument. Add it or remove the placeholder.");
                return Values.write(parameters[index]);
            }
        }
        return value;
    }
}
