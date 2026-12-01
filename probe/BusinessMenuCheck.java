import com.vmharvest.agent.BusinessMenu;
import com.vmharvest.agent.OcrClient;
import org.json.JSONObject;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Offline checks for the two fixed ordinary menus. Does not operate Android input. */
public class BusinessMenuCheck {
    static final BusinessMenu policy = BusinessMenu.INSTANCE;
    static final JSONObject empty = new JSONObject();
    static final JSONObject bagOption = new JSONObject().put("all", false).put("inventory", true).put("role_info", false);
    static final JSONObject roleOption = new JSONObject().put("role_info", true);

    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void reject(Runnable call) {
        try { call.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("unexpected actionable target");
    }

    public static void main(String[] args) {
        BusinessMenu.Menu bag = BusinessMenu.Menu.INVENTORY, role = BusinessMenu.Menu.ROLE;
        check(policy.requested(empty, empty) == null);
        check(policy.requested(empty, bagOption) == bag);
        check(policy.requested(empty, roleOption) == role);
        JSONObject explicit = new JSONObject().put("business_action", "open_role_info");
        check(policy.requested(explicit, empty) == role && policy.requested(explicit, roleOption) == role);
        reject(() -> policy.requested(explicit, bagOption));
        reject(() -> policy.requested(empty, new JSONObject().put("inventory", true).put("role_info", true)));
        reject(() -> policy.requested(explicit, new JSONObject().put("all", true)));
        reject(() -> policy.requested(empty, new JSONObject().put("other", true)));
        reject(() -> policy.requested(new JSONObject().put("business_action", "click"), empty));
        reject(() -> policy.requested(new JSONObject().put("business_action", new JSONObject().put("x", 30)), empty));

        List<String> hints = List.of("修仙道");
        OcrClient.Block anchor = new OcrClient.Block("修仙道", 10, 10, 80, 35);
        OcrClient.Block button = new OcrClient.Block("背包", 100, 180, 150, 215);
        OcrClient.Block character = new OcrClient.Block("角色", 230, 160, 290, 203);
        check(policy.locate(bag, hints, List.of(anchor, button, character), 720, 1280).getButton() == button);
        check(policy.locate(role, hints, List.of(anchor, button, character), 720, 1280).getButton() == character);
        reject(() -> policy.locate(bag, hints, List.of(button), 720, 1280));
        reject(() -> policy.locate(bag, hints, List.of(anchor, button, button), 720, 1280));
        reject(() -> policy.locate(bag, hints, List.of(anchor, new OcrClient.Block("我的背包", 10, 90, 50, 130)), 720, 1280));
        reject(() -> policy.locate(bag, hints, List.of(anchor, button), 100, 100));
        reject(() -> policy.locate(bag, List.of("背包"), List.of(button), 720, 1280));

        check(policy.blocked("org.test.game", () -> "org.test.game", () -> false) == null);
        check(policy.blocked("org.test.game", () -> "", () -> false).contains("foreground"));
        check(policy.blocked("org.test.game", () -> "org.test.other", () -> false).contains("foreground"));
        AtomicBoolean stop = new AtomicBoolean();
        check(policy.blocked("org.test.game", () -> { stop.set(true); return "org.test.game"; }, stop::get).equals("cancel_requested"));
        System.out.println("Ordinary business menu policy checks passed");
    }
}
