import com.sun.net.httpserver.HttpServer;
import com.vmharvest.agent.GameScripts;
import com.vmharvest.agent.ScriptLibrary;
import com.vmharvest.agent.ScriptStore;
import com.vmharvest.agent.UpdateClient;
import kotlin.Unit;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import org.json.JSONObject;

/** Ordinary JSON script routing and scoped updates, using only a loopback fixture. */
public class GameScriptsCheck {
    static final Map<String, byte[]> responses = new ConcurrentHashMap<>();
    static final AtomicInteger legacyReads = new AtomicInteger();
    static final GameScripts games = GameScripts.INSTANCE;

    static String flow(String key, int id, String pkg) {
        return "{\"game\":{\"key\":\"" + key + "\",\"dispatcher_game_id\":" + id
                + ",\"package\":\"" + pkg + "\"},\"blocks\":{\"page\":{\"steps\":[{\"action\":\"shot\","
                + "\"name\":\"" + key + "\"}]}},\"flows\":{\"full\":{\"blocks\":[\"page\"]}}}";
    }

    static void publish(String key, String version, String source) throws Exception {
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String base = "/releases/" + key + "/";
        String manifest = "{\"schema\":1,\"version\":\"" + version + "\",\"game_key\":\"" + key
                + "\",\"files\":[{\"path\":\"flow.json\",\"size\":" + bytes.length + ",\"sha256\":\"" + sha + "\"}]}";
        responses.put(base + version + "/flow.json", bytes);
        responses.put(base + "latest.json", manifest.getBytes(StandardCharsets.UTF_8));
    }

    static void check(boolean condition) {
        if (!condition) throw new AssertionError("game selection or release isolation failed");
    }

    static void rejected(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid game target accepted");
    }

    static UpdateClient.Outcome sync(String base, ScriptStore store) {
        return new UpdateClient(base, store.getGameKey(), 1, store, s -> Unit.INSTANCE)
                .checkAndApply(false).getOutcome();
    }

    public static void main(String[] args) throws Exception {
        Path files = Path.of(args[0]);
        ScriptStore a = new ScriptStore(files.toFile(), "mhxzx");
        ScriptStore b = new ScriptStore(files.toFile(), "cyhx");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/releases/latest.json")) legacyReads.incrementAndGet();
            byte[] body = responses.get(path);
            if (body == null) exchange.sendResponseHeaders(404, -1);
            else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            publish("mhxzx", "1", flow("mhxzx", 0, "org.test.gamea"));
            publish("cyhx", "1", flow("cyhx", 9001, "org.test.gameb"));
            check(sync(base, a) == UpdateClient.Outcome.UPDATED);
            check(sync(base, b) == UpdateClient.Outcome.UPDATED);
            check(sync(base, b) == UpdateClient.Outcome.UP_TO_DATE);
            check(a.loadScript().getGame().getPackageName().equals("org.test.gamea"));
            check(b.loadScript().getGame().getPackageName().equals("org.test.gameb"));
            check(a.loadScript().flowNames().equals(b.loadScript().flowNames()));
            SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                    GameScriptsCheck.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                    (proxy, method, params) -> {
                        if (method.getName().equals("getString")) return params[1];
                        throw new UnsupportedOperationException(method.getName());
                    });
            ScriptLibrary libA = new ScriptLibrary(a, prefs), libB = new ScriptLibrary(b, prefs);
            JSONObject order = new JSONObject().put("flow_name", "full");
            check(libA.selectAndLoad(order, 9004).getSecond().getScript().getGame().getPackageName().equals("org.test.gamea"));
            check(libA.selectAndLoad(order, 9004).getSecond().getScript().stepsOf("full").get(0).getName().equals("mhxzx"));
            check(libB.selectAndLoad(order, 9001).getSecond().getScript().stepsOf("full").get(0).getName().equals("cyhx"));
            check(libB.selectAndLoad(order, 9001).getSecond().getJson().getJSONObject("game").optString("package").equals("org.test.gameb"));
            rejected(() -> libA.selectAndLoad(order, 9001));
            rejected(() -> libA.selectAndLoad(new JSONObject().put("flow_name", "../../cyhx/flow"), 9004));
            Path variant = a.getRoot().toPath().resolve("flows/full.json");
            Files.createDirectories(variant.getParent());
            Files.writeString(variant, flow("mhxzx", 9004, "org.test.gameb"));
            rejected(() -> libA.selectAndLoad(order, 9004));
            Files.delete(variant);
            check(games.resolve(files.toFile(), 9004, "").equals("mhxzx"));
            check(games.resolve(files.toFile(), 9001, "").equals("cyhx"));
            rejected(() -> games.resolve(files.toFile(), 9004, "cyhx"));
            rejected(() -> games.resolve(files.toFile(), 9006, ""));
            rejected(() -> new ScriptStore(files.toFile(), "../cyhx"));

            for (String wrong : new String[]{
                    flow("mhxzx", 9004, "org.test.gamea"),
                    flow("cyhx", 9001, "game.exe"),
                    flow("cyhx", 9001, "org.test.gameb").replace("\"flows\":",
                            "\"python_flows\":{\"full\":{}},\"flows\":")}) {
                publish("cyhx", "2", wrong);
                check(sync(base, b) == UpdateClient.Outcome.FAILED);
                check(b.currentVersion().equals("1"));
            }
            ScriptStore duplicate = new ScriptStore(files.toFile(), "duplicate");
            publish("duplicate", "1", flow("duplicate", 9001, "org.test.other"));
            check(sync(base, duplicate) == UpdateClient.Outcome.UPDATED);
            rejected(() -> games.resolve(files.toFile(), 9001, ""));
            check(!games.canClaim(files.toFile(), "cyhx"));
            check(games.canClaim(files.toFile(), "mhxzx"));
            check(games.resolve(files.toFile(), 9001, "cyhx").equals("cyhx"));

            ScriptStore missing = new ScriptStore(files.toFile(), "unpublished");
            responses.put("/releases/latest.json", responses.get("/releases/cyhx/latest.json"));
            check(sync(base, missing) == UpdateClient.Outcome.FAILED);
            check(missing.currentVersion().isEmpty());
            check(legacyReads.get() == 1);
            System.out.println("Android JSON sync and game isolation passed");
        } finally {
            server.stop(0);
        }
    }
}
