package dev.viniciusith.syncer.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small dependency-free JSON codec used by the core models. It supports the
 * subset of JSON required by the manifest and selection files and rejects
 * malformed input with {@link IllegalArgumentException}.
 */
final class SyncJson {
    private static final int MAX_DEPTH = 128;

    private SyncJson() {
    }

    static Map<String, Object> object(Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("object() requires alternating keys and values");
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    static String stringify(Object value) {
        StringBuilder builder = new StringBuilder();
        appendValue(builder, value);
        return builder.toString();
    }

    static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON text must not be null");
        }
        Parser parser = new Parser(text);
        parser.skipWhitespace();
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (parser.pos != text.length()) {
            throw parser.error("Unexpected trailing characters");
        }
        return value;
    }

    static Map<String, Object> asObject(Object value, String what) {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException(what + " must be a JSON object");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException(what + " contains a non-string key");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    static List<Object> asArray(Object value, String what) {
        if (!(value instanceof List<?> raw)) {
            throw new IllegalArgumentException(what + " must be a JSON array");
        }
        List<Object> result = new ArrayList<>(raw.size());
        for (Object item : raw) {
            result.add(item);
        }
        return result;
    }

    static String asString(Object value, String what) {
        if (value instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException(what + " must be a string");
    }

    static long asLong(Object value, String what) {
        if (value instanceof BigDecimal number) {
            try {
                return number.longValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException(what + " must be an integer", e);
            }
        }
        if (value instanceof Long l) {
            return l;
        }
        if (value instanceof Integer i) {
            return i;
        }
        throw new IllegalArgumentException(what + " must be an integer");
    }

    static int asInt(Object value, String what) {
        long number = asLong(value, what);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(what + " is out of range");
        }
        return (int) number;
    }

    static boolean asBoolean(Object value, String what) {
        if (value instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException(what + " must be a boolean");
    }

    static Object required(Map<String, Object> object, String key, String what) {
        if (!object.containsKey(key) || object.get(key) == null) {
            throw new IllegalArgumentException(what + "." + key + " is required");
        }
        return object.get(key);
    }

    static Map<String, Object> requiredObject(Map<String, Object> object, String key, String what) {
        return asObject(required(object, key, what), what + "." + key);
    }

    static List<Object> requiredArray(Map<String, Object> object, String key, String what) {
        return asArray(required(object, key, what), what + "." + key);
    }

    static String requiredString(Map<String, Object> object, String key, String what) {
        return asString(required(object, key, what), what + "." + key);
    }

    static long requiredLong(Map<String, Object> object, String key, String what) {
        return asLong(required(object, key, what), what + "." + key);
    }

    static int requiredInt(Map<String, Object> object, String key, String what) {
        return asInt(required(object, key, what), what + "." + key);
    }

    static boolean requiredBoolean(Map<String, Object> object, String key, String what) {
        return asBoolean(required(object, key, what), what + "." + key);
    }

    private static void appendValue(StringBuilder builder, Object value) {
        if (value == null) {
            builder.append("null");
        } else if (value instanceof String s) {
            appendString(builder, s);
        } else if (value instanceof Boolean b) {
            builder.append(b);
        } else if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte
                || value instanceof java.math.BigInteger) {
            builder.append(value);
        } else if (value instanceof BigDecimal decimal) {
            builder.append(decimal.toPlainString());
        } else if (value instanceof Map<?, ?> map) {
            builder.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON object keys must be strings");
                }
                if (!first) {
                    builder.append(',');
                }
                first = false;
                appendString(builder, key);
                builder.append(':');
                appendValue(builder, entry.getValue());
            }
            builder.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            builder.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    builder.append(',');
                }
                first = false;
                appendValue(builder, item);
            }
            builder.append(']');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass().getName());
        }
    }

    private static void appendString(StringBuilder builder, String value) {
        builder.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\b' -> builder.append("\\b");
                case '\f' -> builder.append("\\f");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (c < 0x20) {
                        builder.append(String.format("\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
                }
            }
        }
        builder.append('"');
    }

    private static final class Parser {
        private final String text;
        private int pos;
        private int depth;

        private Parser(String text) {
            this.text = text;
        }

        private void skipWhitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= text.length()) {
                throw error("Unexpected end of JSON");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> {
                    expectLiteral("true");
                    yield Boolean.TRUE;
                }
                case 'f' -> {
                    expectLiteral("false");
                    yield Boolean.FALSE;
                }
                case 'n' -> {
                    expectLiteral("null");
                    yield null;
                }
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw error("Unexpected character '" + c + "'");
                }
            };
        }

        private Map<String, Object> parseObject() {
            enter();
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                depth--;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != '"') {
                    throw error("Expected a string key");
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != ':') {
                    throw error("Expected ':'");
                }
                pos++;
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (pos >= text.length()) {
                    throw error("Unterminated object");
                }
                char c = text.charAt(pos++);
                if (c == '}') {
                    depth--;
                    return map;
                }
                if (c != ',') {
                    throw error("Expected ',' or '}'");
                }
            }
        }

        private List<Object> parseArray() {
            enter();
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                depth--;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (pos >= text.length()) {
                    throw error("Unterminated array");
                }
                char c = text.charAt(pos++);
                if (c == ']') {
                    depth--;
                    return list;
                }
                if (c != ',') {
                    throw error("Expected ',' or ']'");
                }
            }
        }

        private String parseString() {
            pos++; // opening quote
            StringBuilder builder = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return builder.toString();
                }
                if (c == '\\') {
                    if (pos >= text.length()) {
                        throw error("Unterminated escape sequence");
                    }
                    char escaped = text.charAt(pos++);
                    switch (escaped) {
                        case '"' -> builder.append('"');
                        case '\\' -> builder.append('\\');
                        case '/' -> builder.append('/');
                        case 'b' -> builder.append('\b');
                        case 'f' -> builder.append('\f');
                        case 'n' -> builder.append('\n');
                        case 'r' -> builder.append('\r');
                        case 't' -> builder.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) {
                                throw error("Incomplete unicode escape");
                            }
                            String hex = text.substring(pos, pos + 4);
                            int code;
                            try {
                                code = Integer.parseInt(hex, 16);
                            } catch (NumberFormatException e) {
                                throw error("Invalid unicode escape");
                            }
                            builder.append((char) code);
                            pos += 4;
                        }
                        default -> throw error("Invalid escape sequence '\\" + escaped + "'");
                    }
                } else {
                    if (c < 0x20) {
                        throw error("Unescaped control character in string");
                    }
                    builder.append(c);
                }
            }
            throw error("Unterminated string");
        }

        private Object parseNumber() {
            int start = pos;
            if (text.charAt(pos) == '-') {
                pos++;
                if (pos >= text.length()) {
                    throw error("Invalid number");
                }
            }
            char first = text.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < text.length() && isDigit(text.charAt(pos))) {
                    throw error("Leading zeros are not allowed");
                }
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < text.length() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            } else {
                throw error("Invalid number");
            }
            if (pos < text.length() && text.charAt(pos) == '.') {
                pos++;
                if (pos >= text.length() || !isDigit(text.charAt(pos))) {
                    throw error("Invalid number");
                }
                while (pos < text.length() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= text.length() || !isDigit(text.charAt(pos))) {
                    throw error("Invalid number");
                }
                while (pos < text.length() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            String token = text.substring(start, pos);
            try {
                return new BigDecimal(token);
            } catch (NumberFormatException e) {
                throw error("Invalid number: " + token);
            }
        }

        private void expectLiteral(String literal) {
            if (!text.startsWith(literal, pos)) {
                throw error("Invalid literal");
            }
            pos += literal.length();
        }

        private void enter() {
            depth++;
            if (depth > MAX_DEPTH) {
                throw error("JSON nesting is too deep");
            }
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException("Invalid JSON at position " + pos + ": " + message);
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
