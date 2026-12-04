package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.RootShell

/**
 * 通过 `/dev/uinput` 建虚拟触摸设备来注入。
 *
 * ## 为什么这个通道在真机上大概率拿不到
 *
 * 实测（Mi 10 Pro / MIUI，2026-12）：
 * - 内核确实编译并注册了 uinput（`/sys/class/misc/uinput/dev` = `10:223`）
 * - 但 `/dev/uinput` 节点不存在
 * - `su` 下 `mknod /dev/uinput c 10 223` 返回 `Operation not permitted`
 *   ——不是权限或挂载问题（`/dev` 是可写 tmpfs），是 su 实现限制了 mknod 系统调用
 *
 * 所以这个通道**必须先探测再使用**，探测不到就降级。不要在真机上假设它能用。
 *
 * ## 实现方式
 *
 * uinput 需要在设备侧持续持有 fd 并写 `input_event` 结构体，
 * 纯 shell 做不到。这里采用「一次性 shell 脚本 + 设备节点」的办法：
 * 探测到 `/dev/uinput` 存在且可写时，用 `sendevent` 风格的写法不可行，
 * 所以改为**要求调用方预先放置一个 uinput 辅助程序**（由外部分发）。
 * 没有辅助程序时本通道直接判定不可用。
 *
 * 简而言之：这个类目前是**占位 + 探测**，真正的注入能力取决于设备上
 * 是否存在可用的辅助二进制。不存在就老实降级，不假装支持。
 */
class UinputInputChannel(private val root: RootShell) : InputChannel {

    companion object {
        private const val TAG = "vmharvest-input-uinput"

        /** 外部可放置的辅助程序路径（优先第一个存在的）。 */
        private val HELPER_PATHS = listOf(
            "/data/local/tmp/uinput-touch",
            "/data/adb/uinput-touch",
        )

        private const val UINPUT_NODE = "/dev/uinput"
    }

    override val name: String = "uinput"

    /**
     * 可用性：设备节点存在 + 有辅助程序。
     *
     * 两个条件的探测结果缓存起来——每次点击都探测一遍毫无意义，
     * 而且会让本来就要快的通道变慢。
     */
    private val availability: Boolean by lazy { probe() }

    override fun isAvailable(): Boolean = availability

    private fun probe(): Boolean {
        // 1) 节点存在吗
        val nodeExists = runCatching {
            root.run("test", "-e", UINPUT_NODE).ok
        }.getOrDefault(false)
        if (!nodeExists) {
            Log.i(TAG, "$UINPUT_NODE 不存在，uinput 通道不可用")
            return false
        }
        // 2) 有辅助程序吗
        val helper = HELPER_PATHS.firstOrNull { path ->
            runCatching { root.run("test", "-x", path).ok }.getOrDefault(false)
        }
        if (helper == null) {
            Log.i(TAG, "没有 uinput 辅助程序（${HELPER_PATHS.joinToString("/")}），通道不可用")
            return false
        }
        Log.i(TAG, "uinput 通道可用，辅助程序：$helper")
        return true
    }

    /**
     * 辅助程序的调用约定：
     * ```
     * uinput-touch tap <x> <y>
     * uinput-touch swipe <x1> <y1> <x2> <y2> <duration_ms>
     * uinput-touch longpress <x> <y> <duration_ms>
     * ```
     * 返回码 0 表示成功。
     */
    private fun invoke(vararg args: String): Boolean {
        if (!availability) return false
        val helper = HELPER_PATHS.first()
        val result = runCatching {
            root.run(helper, *args, timeoutMs = 15_000)
        }.getOrElse { e ->
            Log.w(TAG, "uinput 辅助程序调用失败：${e.message}")
            return false
        }
        if (!result.ok) Log.w(TAG, "uinput 辅助程序返回 ${result.code}：${result.stderr.take(120)}")
        return result.ok
    }

    override fun tap(x: Int, y: Int): Boolean = invoke("tap", x.toString(), y.toString())

    override fun longPress(x: Int, y: Int, durationMs: Int): Boolean =
        invoke("longpress", x.toString(), y.toString(), durationMs.toString())

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        invoke("swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), durationMs.toString())

    override fun key(code: String): Boolean = root.key(code)

    override fun keyCode(code: Int): Boolean = root.keyCode(code)

    override fun inputText(text: String): Boolean = root.inputText(text)
}
