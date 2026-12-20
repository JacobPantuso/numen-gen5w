package numen;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small JSON reader and writer for the protocol's messages: objects become LinkedHashMap, arrays ArrayList, numbers
 * Long (or Double when fractional), plus String, Boolean and null. No dependency, so it runs on the desktop JVM too.
 */
final class Json {
    /** the protocol's limit: objects and arrays nest at most this deep */
    static final int MAX_DEPTH = 16;

    private final String s;
    private int at, depth;

    private Json(String s) {
        this.s = s;
    }

    static Map<String, Object> object(String text) {
        Object o = parse(text);
        if (!(o instanceof Map)) throw new IllegalArgumentException("not an object");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) o;
        return m;
    }

    static Object parse(String text) {
        Json p = new Json(text);
        Object v = p.value();
        p.ws();
        if (p.at != text.length()) throw new IllegalArgumentException("trailing data");
        return v;
    }

    private void ws() {
        while (at < s.length() && " \t\r\n".indexOf(s.charAt(at)) >= 0) at++;
    }

    private char next() {
        if (at >= s.length()) throw new IllegalArgumentException("unexpected end");
        return s.charAt(at++);
    }

    private Object value() {
        ws();
        char c = next();
        switch (c) {
            case '{': return nested(true);
            case '[': return nested(false);
            case '"': return string();
            case 't': expect("rue"); return Boolean.TRUE;
            case 'f': expect("alse"); return Boolean.FALSE;
            case 'n': expect("ull"); return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number(c);
                throw new IllegalArgumentException("unexpected character");
        }
    }

    private void expect(String rest) {
        for (int i = 0; i < rest.length(); i++) {
            if (next() != rest.charAt(i)) throw new IllegalArgumentException("bad literal");
        }
    }

    /** an object or an array, refused past MAX_DEPTH levels */
    private Object nested(boolean obj) {
        if (++depth > MAX_DEPTH) throw new IllegalArgumentException("nesting deeper than " + MAX_DEPTH);
        try {
            return obj ? (Object) object() : (Object) array();
        } finally {
            depth--;
        }
    }

    private Map<String, Object> object() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        ws();
        if (at < s.length() && s.charAt(at) == '}') {
            at++;
            return m;
        }
        while (true) {
            ws();
            if (next() != '"') throw new IllegalArgumentException("key");
            String k = string();
            ws();
            if (next() != ':') throw new IllegalArgumentException("colon");
            m.put(k, value());
            ws();
            char c = next();
            if (c == '}') return m;
            if (c != ',') throw new IllegalArgumentException("comma");
        }
    }

    private List<Object> array() {
        List<Object> a = new ArrayList<Object>();
        ws();
        if (at < s.length() && s.charAt(at) == ']') {
            at++;
            return a;
        }
        while (true) {
            a.add(value());
            ws();
            char c = next();
            if (c == ']') return a;
            if (c != ',') throw new IllegalArgumentException("comma");
        }
    }

    private String string() {
        StringBuilder sb = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') return sb.toString();
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            char e = next();
            switch (e) {
                case '"': case '\\': case '/': sb.append(e); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    if (at + 4 > s.length()) throw new IllegalArgumentException("escape");
                    sb.append((char) Integer.parseInt(s.substring(at, at + 4), 16));
                    at += 4;
                    break;
                default: throw new IllegalArgumentException("escape");
            }
        }
    }

    private Object number(char first) {
        int start = at - 1;
        boolean frac = false;
        while (at < s.length() && "+-0123456789.eE".indexOf(s.charAt(at)) >= 0) {
            if (".eE".indexOf(s.charAt(at)) >= 0) frac = true;
            at++;
        }
        String t = s.substring(start, at);
        if (first == '-' && t.length() == 1) throw new IllegalArgumentException("number");
        return frac ? (Object) Double.valueOf(t) : (Object) Long.valueOf(t);
    }

    static String write(Object o) {
        StringBuilder sb = new StringBuilder();
        append(sb, o);
        return sb.toString();
    }

    private static void append(StringBuilder sb, Object o) {
        if (o == null) {
            sb.append("null");
        } else if (o instanceof String) {
            quote(sb, (String) o);
        } else if (o instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(':');
                append(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object v : (List<?>) o) {
                if (!first) sb.append(',');
                first = false;
                append(sb, v);
            }
            sb.append(']');
        } else {
            sb.append(o.toString());   // numbers and booleans
        }
    }

    private static void quote(StringBuilder sb, String str) {
        sb.append('"');
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }
}
