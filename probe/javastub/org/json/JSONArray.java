package org.json;

import java.util.ArrayList;
import java.util.List;

/** 离线校验用的最小 JSONArray 实现。 */
public class JSONArray {
    public Object get(int i) {
        if (i < 0 || i >= values.size()) throw new JSONException("array index out of range");
        return values.get(i);
    }
    final List<Object> values;

    public JSONArray() { this.values = new ArrayList<>(); }

    public JSONArray(String json) { this.values = new JSONObject("{\"items\":" + json + "}").getJSONArray("items").values; }

    JSONArray(List<Object> values) { this.values = values; }

    public JSONArray(java.util.Collection<?> values) { this.values = new ArrayList<>(values); }

    public String getString(int index) { return (String) get(index); }

    public long getLong(int index) { return ((Number) get(index)).longValue(); }

    public int length() { return values.size(); }

    public Object opt(int index) {
        return index >= 0 && index < values.size() ? values.get(index) : null;
    }

    public JSONObject optJSONObject(int index) {
        Object v = opt(index);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public JSONObject getJSONObject(int index) {
        JSONObject value = optJSONObject(index);
        if (value == null) throw new JSONException("expected object at " + index);
        return value;
    }

    public JSONArray optJSONArray(int index) {
        Object v = opt(index);
        return v instanceof JSONArray ? (JSONArray) v : null;
    }

    public String optString(int index) {
        Object v = opt(index);
        return v == null ? "" : (v instanceof String ? (String) v : String.valueOf(v));
    }

    public int optInt(int index) { return optInt(index, 0); }

    public int optInt(int index, int fallback) {
        Object v = opt(index);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Double.parseDouble((String) v); } catch (NumberFormatException e) { return fallback; }
        }
        return fallback;
    }

    public JSONArray put(Object value) { values.add(value); return this; }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JSONObject.Writer.write(values.get(i)));
        }
        return sb.append(']').toString();
    }
}
