import android.content.Context;
import com.vmharvest.agent.AppConfig;
import com.vmharvest.agent.OcrClient;
import com.vmharvest.agent.OcrEngine;
import com.vmharvest.agent.OcrSettings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** JVM fixture. Each request is answered in memory. */
public final class OcrTaskSettingsCheck {
    private static final List<String> requests = new ArrayList<>();

    private static final class Response extends HttpURLConnection {
        Response(URL url) { super(url); }
        public void connect() {}
        public void disconnect() {}
        public boolean usingProxy() { return false; }
        public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        public int getResponseCode() { return 200; }
        public InputStream getInputStream() {
            requests.add(url.getHost() + url.getPath() + ":" + getConnectTimeout() + ":" + getReadTimeout());
            String lines = url.getHost().equals("empty") ? "" :
                "{\"text\":\"low\",\"score\":0.3,\"bbox\":[0,0,1,1]}," +
                "{\"text\":\"high\",\"score\":0.9,\"bbox\":[0,0,1,1]}";
            String body = "{\"data\":{\"lines\":[" + lines + "]}}";
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static OcrEngine task(OcrSettings.Mode mode, String host, int timeout, float score, boolean fallback) {
        JSONObject section = new JSONObject().put("mode", mode.getWire()).put("remote_url", "http://" + host)
            .put("timeout_ms", timeout).put("min_score", score).put("fallback_to_embedded", fallback);
        return OcrEngine.Companion.resolve(new Context(), new JSONObject().put("ocr", section), new AppConfig());
    }

    private static void expect(OcrEngine engine, String channel, String... words) {
        List<String> texts = engine.recognize(new byte[]{1}).stream().map(OcrClient.Block::getText).toList();
        if (!texts.equals(List.of(words)) || !engine.getLastChannel().equals(channel)) {
            throw new AssertionError(texts + " / " + engine.getLastChannel());
        }
    }

    public static void main(String[] args) {
        URL.setURLStreamHandlerFactory(protocol -> !protocol.equals("http") ? null : new URLStreamHandler() {
            protected HttpURLConnection openConnection(URL url) { return new Response(url); }
        });
        OcrEngine first = task(OcrSettings.Mode.REMOTE, "first", 2100, 0.2f, false);
        expect(first, "remote", "low", "high");
        OcrEngine second = task(OcrSettings.Mode.AUTO, "second", 4000, 0.8f, true);
        expect(second, "auto(remote)", "high");
        if (!first.getLastChannel().equals("remote")) throw new AssertionError("shared task diagnostics");
        expect(first, "remote", "low", "high");
        expect(task(OcrSettings.Mode.OFF, "unused", 20, 0.2f, true), "off");
        expect(task(OcrSettings.Mode.REMOTE, "empty", 3000, 0.2f, false), "remote(无结果)");
        expect(task(OcrSettings.Mode.AUTO, "empty", 1000, 0.2f, false), "auto(embedded)", "embedded");
        expect(task(OcrSettings.Mode.REMOTE, "empty", 1100, 0.2f, true), "remote→embedded", "embedded");
        List<String> expected = List.of("first/ocr/json:2100:2100", "second/ocr/json:4000:4000",
            "first/ocr/json:2100:2100", "empty/ocr/json:3000:3000", "empty/ocr/json:1000:1000",
            "empty/ocr/json:1100:1100");
        if (!requests.equals(expected)) throw new AssertionError(requests);
        System.out.println("PASS task isolation, addresses, timeouts, score thresholds, auto/remote fallback and off");
    }
}
