package com.vmharvest.agent

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * root 通道：所有设备操作都走 `su -c ...`。
 *
 * 为什么用 root 而不是无障碍：本机实测（MuMu / Android 12 / Adreno 640 软件渲染）
 * 无障碍 `takeScreenshot` 交回来的 HardwareBuffer 三种读法全部失败——
 * getPixels / copyPixelsToBuffer / Canvas 都报 "pixel access is not supported
 * on Config#HARDWARE" 或 "Software rendering doesn't support hardware bitmaps"。
 * root 的 `screencap` 直接读 framebuffer，几十毫秒出图，不受 GPU 上下文影响。
 *
 * 命令通过 ProcessBuilder 传参数数组，不拼 shell 字符串——用户名、路径里
 * 有空格或引号也不会变成命令注入。
 */
class RootShell(private val captureCache: File) {

    companion object {
        private const val TAG = "vmharvest-root"
        private val pngHeader = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        private val pngEnd = byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)

        internal fun completePng(bytes: ByteArray): Boolean =
            bytes.size >= 45 && pngHeader.indices.all { bytes[it] == pngHeader[it] } &&
                pngEnd.indices.all { bytes[bytes.size - pngEnd.size + it] == pngEnd[it] }

        /** 本机上次探到的 su 形态，省得每次都试两遍。 */
        @Volatile
        private var suMode: SuMode = SuMode.UNKNOWN
    }

    enum class SuMode { UNKNOWN, EACH_ARG, DASH_C, NONE }

    data class Result(val code: Int, val stdout: ByteArray, val stderr: String) {
        val ok: Boolean get() = code == 0
        val text: String get() = String(stdout, Charsets.UTF_8)
    }

    /** root 权限是否可用。会真的执行一次 `id`，不是查配置猜的。 */
    fun available(): Boolean = run("id", timeoutMs = 5_000).let { r ->
        r.ok && r.text.contains("uid=0")
    }

    /** 给界面看的 root 体检报告。 */
    fun checkText(): String {
        val started = System.currentTimeMillis()
        val id = run("id")
        val ms = System.currentTimeMillis() - started
        return buildString {
            appendLine("包名：${BuildConfig.APPLICATION_ID}")
            appendLine("SDK：${android.os.Build.VERSION.SDK_INT}")
            appendLine("root 可用：${id.ok && id.text.contains("uid=0")}")
            appendLine("id：${id.text.ifBlank { id.stderr }}")
            appendLine("首次探测耗时：${ms}ms（授过权后每次约 100~300ms）")
        }
    }

    fun run(command: String, vararg args: String, timeoutMs: Long = 20_000): Result {
        // 第一次调用把三种 su 形态都试一遍，记住能用的那个
        if (suMode == SuMode.UNKNOWN) {
            suMode = probeSuMode()
            Log.i(TAG, "su 形态：$suMode")
        }
        return when (suMode) {
            SuMode.EACH_ARG -> exec(arrayOf("su", command) + args, timeoutMs)
            SuMode.DASH_C -> {
                // -c 只接一个字符串，这里单独处理：用单引号包住并转义
                val joined = (listOf(command) + args).joinToString(" ") { quote(it) }
                exec(arrayOf("su", "-c", joined), timeoutMs)
            }
            else -> Result(127, ByteArray(0), "no root: su 不可用")
        }
    }

    private fun probeSuMode(): SuMode {
        // Magisk / 大多数机型：su <命令> <参数...>
        if (exec(arrayOf("su", "id"), 5_000).text.contains("uid=0")) return SuMode.EACH_ARG
        // 老式 su：只接受 su -c "命令串"
        if (exec(arrayOf("su", "-c", "id"), 5_000).text.contains("uid=0")) return SuMode.DASH_C
        return SuMode.NONE
    }

    private fun exec(argv: Array<String>, timeoutMs: Long): Result {
        return try {
            val process = ProcessBuilder(*argv).redirectErrorStream(false).start()
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val outThread = Thread { runCatching { process.inputStream.use { it.copyTo(out) } } }.apply { start() }
            val errThread = Thread { runCatching { process.errorStream.use { it.copyTo(err) } } }.apply { start() }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return Result(124, ByteArray(0), "timeout after ${timeoutMs}ms")
            }
            outThread.join(2_000)
            errThread.join(2_000)
            Result(process.exitValue(), out.toByteArray(), err.toString("UTF-8").trim())
        } catch (t: Throwable) {
            Result(126, ByteArray(0), "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 单引号包裹，内部单引号按 shell 规则转义。 */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // --- 具体动作 ---------------------------------------------------------

    /** 每次截图独占 app 私有文件，避免体检与订单并发时读到另一帧。 */
    fun screenshot(): ByteArray {
        val file = File.createTempFile("capture-", ".png", captureCache)
        try {
            val saved = run("screencap", "-p", file.absolutePath)
            if (saved.ok && file.isFile) {
                val bytes = file.readBytes()
                if (completePng(bytes)) return bytes
            }
            // 有些 ROM 的 su 无法写入应用私有目录，可以直接从二进制管道收图。
            val streamed = run("screencap", "-p")
            if (!streamed.ok || !completePng(streamed.stdout)) throw FrameUnavailable(
                saved.ok || streamed.ok || saved.code == 124 || streamed.code == 124,
                "screencap 未返回完整 PNG（文件模式 ${saved.code}，管道模式 ${streamed.code}）")
            return streamed.stdout
        } finally {
            file.delete()
        }
    }

    fun tap(x: Int, y: Int): Boolean =
        run("input", "tap", x.toString(), y.toString()).ok

    /**
     * 长按。`input tap` 不支持时长，用 `input swipe` 原地不动实现
     * （Android 上 swipe 同起点同终点 + 时长 = 长按，这是通用做法）。
     */
    fun longPress(x: Int, y: Int, durationMs: Int = 800): Boolean =
        run("input", "swipe", x.toString(), y.toString(), x.toString(), y.toString(),
            durationMs.coerceAtLeast(400).toString()).ok

    /**
     * 输入文本。
     *
     * `input text` 只接受 ASCII，中文要另想办法（这里如实报告失败，
     * 不静默吞掉。游戏里要输中文的地方目前没有）。
     */
    fun inputText(text: String): Boolean {
        if (text.any { it.code > 127 }) {
            Log.w(TAG, "input text 不支持中文：$text")
            return false
        }
        // input text 里空格要转义成 %s
        return run("input", "text", text.replace(" ", "%s")).ok
    }

    /** 读屏幕分辨率 `wm size` → "Physical size: 720x1280"。 */
    fun screenSize(): Pair<Int, Int> {
        val text = run("wm", "size").text
        val match = Regex("""(\d+)x(\d+)""").find(text)
        return if (match != null) {
            match.groupValues[1].toInt() to match.groupValues[2].toInt()
        } else {
            720 to 1280
        }
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        run("input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(),
            durationMs.toString()).ok

    fun key(code: String): Boolean = run("input", "keyevent", code).ok

    /** 直接发 Android 键码（Esc=111、Enter=66…），`match.by="press"` 走这里。 */
    fun keyCode(code: Int): Boolean = run("input", "keyevent", code.toString()).ok

    /**
     * 像 `launch("fy.exe","")` 这种值不是 Android 包名的，说明这份脚本
     * 其实是**桌面端**采集器的脚本，跑不到手机上。返回 false，让引擎明确报错，
     * 而不是拿个假包名去 monkey。
     */
    private fun looksLikeAndroidPackage(name: String): Boolean =
        name.isNotBlank() &&
            !name.endsWith(".exe", ignoreCase = true) &&
            Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""").matches(name)

    fun launch(packageName: String, activity: String = "", restart: Boolean = false): Boolean {
        if (!looksLikeAndroidPackage(packageName)) {
            Log.w(TAG, "不是 Android 包名，拒绝启动：$packageName")
            return false
        }
        if (restart) run("am", "force-stop", packageName)
        return if (activity.isNotBlank()) {
            run("am", "start", "-n", "$packageName/$activity").ok
        } else {
            run("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1").ok
        }
    }

    fun forceStop(packageName: String): Boolean = run("am", "force-stop", packageName).ok

    fun foregroundPackage(): String {
        val dump = run("dumpsys", "window").text
        val line = dump.lineSequence().firstOrNull { it.contains("mCurrentFocus") } ?: return ""
        val match = Regex("""u0\s+([A-Za-z0-9_.]+)/""").find(line) ?: return ""
        return match.groupValues[1]
    }

    /**
     * 读当前界面上所有可见文字（uiautomator 的 XML）。
     *
     * 用途：判断"游戏进没进主界面"。加载条阶段包名已经对了，但界面上还没有
     * 主界面的文案，只能靠读文本区分。
     *
     * 游戏是 Unity 渲染的，大部分控件取不到；所以这里**可能返回空**，
     * 调用方必须能接受空结果（当作"还没就绪"），不能据此判定失败。
     */
    fun screenTexts(): List<String> {
        val remote = "/sdcard/vmharvest_ui.xml"
        run("uiautomator", "dump", remote, timeoutMs = 15_000)
        val xml = run("cat", remote, timeoutMs = 10_000).text
        runCatching { run("rm", "-f", remote) }
        if (xml.isBlank()) return emptyList()
        return Regex("""text="([^"]+)"""").findAll(xml)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }
}
