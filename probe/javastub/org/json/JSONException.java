package org.json;

/** 离线校验用：解析失败时抛它，与 Android 的 org.json.JSONException 同名同包。 */
public class JSONException extends RuntimeException {
    public JSONException(String message) {
        super(message);
    }
}
