package android.util;

/**
 * 离线校验用的 android.util.Log 桩：把日志打到 stdout，不抛 Stub 异常。
 *
 * 只用于 probe，不进 APK。
 */
public final class Log {
    private Log() {}

    public static int v(String tag, String msg) { return println("V", tag, msg, null); }
    public static int d(String tag, String msg) { return println("D", tag, msg, null); }
    public static int i(String tag, String msg) { return println("I", tag, msg, null); }
    public static int w(String tag, String msg) { return println("W", tag, msg, null); }
    public static int e(String tag, String msg) { return println("E", tag, msg, null); }

    public static int w(String tag, String msg, Throwable tr) { return println("W", tag, msg, tr); }
    public static int e(String tag, String msg, Throwable tr) { return println("E", tag, msg, tr); }

    private static int println(String level, String tag, String msg, Throwable tr) {
        StringBuilder sb = new StringBuilder("[").append(level).append("] ").append(tag).append(": ").append(msg);
        if (tr != null) sb.append(" (").append(tr).append(')');
        System.out.println(sb);
        return 0;
    }
}
