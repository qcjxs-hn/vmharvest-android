package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.RootShell

/**
 * 通过 `/dev/uinput` 建虚拟触摸设备注入。
 *
 * ## 为什么最终是「root 放权 + 进程内 JNI」
 *
 * 实测（MuMu / Android 12 / x86_64，2026-12-04）：
 *
 * | 条件 | 结果 |
 * |---|---|
 * | 内核支持 | `CONFIG_INPUT_UINPUT=y`，节点 `/dev/uinput` = `10:223` |
 * | 属性 | `root:3011 0660`，SELinux Permissive |
 * | app 进程的组 | `3003 9997 20046 50046` —— **不含 3011** |
 * | root 能否 chmod | **能**，`chmod 666 /dev/uinput` 成功 |
 * | Java 能否发 ioctl | **不能**，`libcore.io.Libcore.os` 实际是 `BlockGuardOs`，无 ioctl |
 *
 * 所以：root 把节点权限放开一次，之后 app **在进程内**用 JNI 建设备、
 * 写事件。不需要常驻 helper 进程，也不需要每次点击都走 su。
 *
 * ## 设备生命周期
 *
 * 建好的虚拟设备在系统里是一个常驻输入设备（`/dev/input/eventN`）。
 * 为了不在系统里堆垃圾设备，[connect] 建一次，[close] 销毁一次，
 * 一个采集任务对应一个生命周期。
 *
 * ## 失败要诚实
 *
 * 权限没放开、节点不存在、内核拒绝 setup——每种都返回明确的 errno 原因，
 * 由 [InputChannels] 决定降级。**不要假装支持**。
 */
class UinputInputChannel(
    private val root: RootShell,
    private val screenWidth: Int,
    private val screenHeight: Int,
) : InputChannel {

    companion object {
        private const val TAG = "vmharvest-input-uinput"
        private const val NODE = "/dev/uinput"

        /** 权限放开的执行次数上限：同一个进程内只做一次。 */
        @Volatile
        private var granted = false
    }

    override val name: String = "uinput"

    /** 建好的设备 fd；<0 表示没建成。 */
    @Volatile
    private var fd: Int = -1

    /** 最近一次失败原因，给日志用。 */
    @Volatile
    var lastError: String = ""
        private set

    private val width = if (screenWidth > 0) screenWidth else 720
    private val height = if (screenHeight > 0) screenHeight else 1280

    /**
     * 可用性：原生库能加载 + 节点存在 + 能把权限放开。
     *
     * 这里**不建设备**——建设备有副作用（系统里多一个输入设备），
     * 留到 [connect] 真正要用的时候做。
     */
    override fun isAvailable(): Boolean {
        if (!UinputNative.loaded) {
            lastError = "原生库 libuinput_touch.so 没加载成功"
            Log.i(TAG, lastError)
            return false
        }
        val exists = runCatching { root.run("test", "-e", NODE).ok }.getOrDefault(false)
        if (!exists) {
            lastError = "$NODE 不存在"
            Log.i(TAG, lastError)
            return false
        }
        if (!ensureGranted()) {
            lastError = "root 无法放开 $NODE 权限"
            Log.i(TAG, lastError)
            return false
        }
        return true
    }

    /**
     * root 把节点权限放开到 0666，让 app 进程能 open。
     *
     * 只改权限位，不改属主：节点本来就在 root 手里，改动面越小越好，
     * 而且这样即便 app 被卸载，设备状态也和原来一致。
     */
    private fun ensureGranted(): Boolean {
        if (granted) return true
        val chmod = runCatching { root.run("chmod", "666", NODE) }.getOrNull()
        if (chmod == null || !chmod.ok) {
            Log.w(TAG, "chmod $NODE 失败：${chmod?.stderr?.take(120)}")
            return false
        }
        granted = true
        Log.i(TAG, "$NODE 权限已放开（0666），app 进程可 open")
        return true
    }

    /**
     * 建虚拟设备。失败返回 false，[lastError] 里有具体原因。
     */
    override fun connect(): Boolean {
        if (fd >= 0) return true
        if (!isAvailable()) return false
        val result = runCatching { UinputNative.open(width, height) }.getOrElse { e ->
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Log.w(TAG, "建虚拟设备抛异常：$lastError")
            return false
        }
        if (result < 0) {
            lastError = UinputNative.describe(result)
            Log.w(TAG, "建虚拟设备失败：$lastError")
            return false
        }
        fd = result
        Log.i(TAG, "虚拟触摸设备已建立：fd=$fd，范围 ${width}x$height")
        return true
    }

    private fun requireFd(): Int {
        if (fd < 0 && !connect()) return -1
        return fd
    }

    override fun tap(x: Int, y: Int): Boolean {
        val d = requireFd()
        if (d < 0) return false
        return runCatching { UinputNative.tap(d, x, y) }
            .onFailure { Log.w(TAG, "tap 异常：${it.message}") }
            .getOrDefault(false)
            .also { if (!it) lastError = "tap 写入被拒绝" }
    }

    override fun longPress(x: Int, y: Int, durationMs: Int): Boolean = timedTap(x, y, durationMs.coerceAtLeast(400))

    override fun timedTap(x: Int, y: Int, durationMs: Int): Boolean {
        val d = requireFd()
        if (d < 0) return false
        return runCatching { UinputNative.longPress(d, x, y, durationMs) }
            .onFailure { Log.w(TAG, "longPress 异常：${it.message}") }
            .getOrDefault(false)
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val d = requireFd()
        if (d < 0) return false
        return runCatching { UinputNative.swipe(d, x1, y1, x2, y2, durationMs.coerceAtLeast(80)) }
            .onFailure { Log.w(TAG, "swipe 异常：${it.message}") }
            .getOrDefault(false)
    }

    // 按键和文本不走 uinput：虚拟设备只声明了触摸能力，
    // 发键码要再建一个键盘设备，收益不抵复杂度。
    override fun key(code: String): Boolean = root.key(code)

    override fun keyCode(code: Int): Boolean = root.keyCode(code)

    override fun inputText(text: String): Boolean = root.inputText(text)

    override fun close() {
        val d = fd
        fd = -1
        if (d < 0) return
        runCatching { UinputNative.close(d) }
            .onFailure { Log.w(TAG, "销毁虚拟设备失败：${it.message}") }
    }
}
