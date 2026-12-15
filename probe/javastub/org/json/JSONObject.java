package org.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 离线校验用的最小 JSON 值实现（行为对齐 Android org.json）。 */
public class JSONObject {
    public static final Object NULL = null;
    protected final Map<String, Object> map = new LinkedHashMap<>();

    public JSONObject() {}

    public JSONObject(String text) { new Parser(text, this).run(); }

    public boolean has(String name) { return map.containsKey(name); }

    public Object opt(String name) { return map.get(name); }
    public Object get(String name) {
        if (!map.containsKey(name)) throw new JSONException("missing " + name);
        return map.get(name);
    }
    public JSONArray getJSONArray(String name) {
        JSONArray result = optJSONArray(name);
        if (result == null) throw new JSONException("not an array: " + name);
        return result;
    }

    public JSONObject optJSONObject(String name) {
        Object v = map.get(name);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public JSONArray optJSONArray(String name) {
        Object v = map.get(name);
        return v instanceof JSONArray ? (JSONArray) v : null;
    }

    public String optString(String name) { return optString(name, ""); }

    public String optString(String name, String fallback) {
        Object v = map.get(name);
        if (v == null) return fallback;
        if (v instanceof String) return (String) v;
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return fallback;
    }

    public int getInt(String name) { return ((Number) get(name)).intValue(); }

    public int optInt(String name) { return optInt(name, 0); }

    public long optLong(String name, long fallback) {
        Object v = map.get(name);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); }
        catch (NumberFormatException error) { return fallback; }
    }

    public int optInt(String name, int fallback) {
        Object v = map.get(name);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Double.parseDouble((String) v); } catch (NumberFormatException e) { return fallback; }
        }
        return fallback;
    }

    public double optDouble(String name, double fallback) {
        Object v = map.get(name);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble((String) v); } catch (NumberFormatException e) { return fallback; }
        }
        return fallback;
    }

    public boolean optBoolean(String name) { return optBoolean(name, false); }

    public boolean optBoolean(String name, boolean fallback) {
        Object v = map.get(name);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return fallback;
    }

    public String getString(String name) {
        Object value = get(name);
        if (!(value instanceof String)) throw new JSONException("not a string: " + name);
        return (String) value;
    }

    public JSONObject getJSONObject(String name) {
        JSONObject v = optJSONObject(name);
        if (v == null) throw new JSONException("JSONObject[" + name + "] not found");
        return v;
    }

    public JSONObject put(String name, boolean value) { return put(name, Boolean.valueOf(value)); }
    public JSONObject put(String name, int value) { return put(name, Integer.valueOf(value)); }
    public JSONObject put(String name, long value) { return put(name, Long.valueOf(value)); }
    public JSONObject put(String name, double value) { return put(name, Double.valueOf(value)); }
    public JSONObject put(String name, Object value) {
        map.put(name, value);
        return this;
    }

    public int length() { return map.size(); }

    /** 与 Android org.json 一致：返回 key 的迭代器。 */
    public java.util.Iterator<String> keys() { return map.keySet().iterator(); }

    @Override
    public String toString() { return Writer.write(this); }

    /** 极简递归下降解析器。 */
    static final class Parser {
        private final String text;
        private final JSONObject root;
        private int pos;

        Parser(String text, JSONObject root) {
            this.text = text;
            this.root = root;
        }

        void run() {
            Object value = value();
            if (!(value instanceof JSONObject)) throw new JSONException("top-level is not an object");
            root.map.clear();
            root.map.putAll(((JSONObject) value).map);
        }

        private void ws() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }

        private char peek() {
            ws();
            if (pos >= text.length()) throw new JSONException("unexpected end");
            return text.charAt(pos);
        }

        private Object value() {
            char c = peek();
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': literal("true"); return Boolean.TRUE;
                case 'f': literal("false"); return Boolean.FALSE;
                case 'n': literal("null"); return null;
                default: return number();
            }
        }

        private void literal(String word) {
            if (!text.startsWith(word, pos)) throw new JSONException("bad literal at " + pos);
            pos += word.length();
        }

        private JSONObject object() {
            JSONObject obj = new JSONObject();
            pos++;
            if (peek() == '}') { pos++; return obj; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (text.charAt(pos) != ':') throw new JSONException("missing colon at " + pos);
                pos++;
                obj.map.put(key, value());
                char c = peek();
                pos++;
                if (c == '}') return obj;
                if (c != ',') throw new JSONException("missing comma at " + pos);
            }
        }

        private JSONArray array() {
            JSONArray arr = new JSONArray(new ArrayList<Object>());
            pos++;
            if (peek() == ']') { pos++; return arr; }
            while (true) {
                arr.values.add(value());
                char c = peek();
                pos++;
                if (c == ']') return arr;
                if (c != ',') throw new JSONException("missing comma at " + pos);
            }
        }

        private String string() {
            ws();
            if (text.charAt(pos) != '"') throw new JSONException("missing quote at " + pos);
            pos++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                char c = text.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = text.charAt(pos++);
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        private Object number() {
            int start = pos;
            while (pos < text.length() && "+-0123456789.eE".indexOf(text.charAt(pos)) >= 0) pos++;
            String raw = text.substring(start, pos);
            if (raw.isEmpty()) throw new JSONException("bad number at " + start);
            if (raw.contains(".") || raw.contains("e") || raw.contains("E")) return Double.parseDouble(raw);
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                return Long.parseLong(raw);
            }
        }
    }

    static final class Writer {
        static String write(Object value) {
            if (value instanceof JSONObject) {
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<String, Object> entry : ((JSONObject) value).map.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(write(entry.getKey())).append(":").append(write(entry.getValue()));
                }
                return sb.append('}').toString();
            }
            if (value instanceof JSONArray) return ((JSONArray) value).toString();
            if (value instanceof String) {
                StringBuilder out = new StringBuilder("\"");
                for (char c : ((String) value).toCharArray()) {
                    if (c == '"' || c == '\\') out.append('\\').append(c);
                    else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
                return out.append('"').toString();
            }
            return String.valueOf(value);
        }
    }
}
