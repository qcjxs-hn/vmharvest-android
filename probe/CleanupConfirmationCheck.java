import com.vmharvest.agent.MainActivity.CleanupSelection;
import kotlin.Unit;
import java.io.UncheckedIOException;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Checks the operator's selection stays bound to the exact receipt. No device or network is used. */
public class CleanupConfirmationCheck {
    public static void main(String[] args) {
        CleanupSelection original = new CleanupSelection("order-A", "phone-A", "origin-A", "session-A");
        for (CleanupSelection changed : Arrays.asList(
                null,
                new CleanupSelection("order-B", "phone-A", "origin-A", "session-A"),
                new CleanupSelection("order-A", "phone-B", "origin-A", "session-A"),
                new CleanupSelection("order-A", "phone-A", "origin-B", "session-A"),
                new CleanupSelection("order-A", "phone-A", "origin-A", "session-B"))) {
            String result = original.submit(changed, id -> { throw new AssertionError("stale receipt submitted"); });
            if (!result.contains("变更")) throw new AssertionError("stale receipt not reported");
        }
        AtomicInteger calls = new AtomicInteger();
        String failed = original.submit(original, id -> {
            calls.incrementAndGet();
            throw new UncheckedIOException(new IOException("fixture-secret"));
        });
        if (failed.contains("fixture-secret") || !failed.contains("重试")) throw new AssertionError("unsafe error");
        String confirmed = original.submit(original, id -> {
            if (!id.equals("order-A")) throw new AssertionError("unexpected task");
            calls.incrementAndGet();
            return Unit.INSTANCE;
        });
        if (calls.get() != 2 || !confirmed.contains("已确认")) throw new AssertionError("retry failed");
        System.out.println("Android manual cleanup selection checks passed");
    }
}
