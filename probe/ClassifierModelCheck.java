import com.vmharvest.agent.ScreenshotClassifier;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.Arrays;

/** Host JVM, real Microsoft CPU ONNX Runtime. Arguments: empty private directory and classifier_fixtures.py output. */
public final class ClassifierModelCheck {
    private static Method predict;
    private static void expectLabel(ScreenshotClassifier.Snapshot snapshot, String value) throws Exception {
        if (!value.equals(predict.invoke(snapshot, new float[3 * 224 * 224]))) throw new AssertionError(value);
    }

    private static void install(ScreenshotClassifier store, Path fixtures, String name) throws Exception {
        try (InputStream input = Files.newInputStream(fixtures.resolve(name + ".onnx"))) { store.install(input); }
    }

    public static void main(String[] args) throws Exception {
        Constructor<ScreenshotClassifier> ctor = ScreenshotClassifier.class.getDeclaredConstructor(File.class);
        ctor.setAccessible(true);
        ScreenshotClassifier store = ctor.newInstance(new File(args[0]));
        Path fixtures = Path.of(args[1]);
        predict = Arrays.stream(ScreenshotClassifier.Snapshot.class.getDeclaredMethods())
                .filter(m -> m.getName().startsWith("predict") && m.getReturnType() == String.class)
                .findFirst().orElseThrow();
        if (store.getInstalled() || store.snapshot() != null) throw new AssertionError("unconfigured");
        install(store, fixtures, "inventory");
        try (var old = store.snapshot()) {
            expectLabel(old, "inventory");
            install(store, fixtures, "role_info");
            for (String name : new String[]{"invalid_shape", "extra_output_values", "invalid_scores", "nonfinite",
                                            "external", "custom"}) {
                try { install(store, fixtures, name); throw new AssertionError("accepted " + name); }
                catch (Exception expected) { /* previously approved model remains active */ }
            }
            try (var current = store.snapshot()) {
                expectLabel(old, "inventory");
                expectLabel(current, "role_info");
                if (current.classify(new ByteArrayInputStream(new byte[5])) != null) throw new AssertionError("bad PNG");
                install(store, fixtures, "other");
                try (var last = store.snapshot()) { expectLabel(last, "other"); }
                store.remove();
                if (store.snapshot() != null) throw new AssertionError("removed");
                expectLabel(current, "role_info");
            }
        }
        System.out.println("PASS three labels, invalid contracts, rollback, pinned task, bad image and removal");
    }
}
