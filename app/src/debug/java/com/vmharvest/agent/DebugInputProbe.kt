package com.vmharvest.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vmharvest.agent.engine.InputMode
import com.vmharvest.agent.engine.UinputNative
import com.vmharvest.agent.engine.UinputInputChannel

/**
 * 输入通道自检（只有 debug 变体注册，见 `src/debug/AndroidManifest.xml`）。
 *
 * 存在的理由：uinput 能不能用是由**运行期条件**决定的——
 * `/dev/uinput` 的权限位、内核是否接受 `UI_DEV_SETUP`。
 * 这些必须在 app 自己的进程里实测，用 adb shell 测出来的结论不作数
 * （uid 不同、组不同）。
 *
 * 用法：
 * ```
 * adb shell am broadcast -a com.vmharvest.agent.DEBUG_INPUT_PROBE \
 *     -n com.vmharvest.agent/.DebugInputProbe \
 *     --es mode uinput --ei x 360 --ei y 640
 * ```
 * 结果打在 logcat，tag `vmharvest-probe`。
 */
class DebugInputProbe : BroadcastReceiver() {

    companion object {
        private const val TAG = "vmharvest-probe"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val mode = intent.getStringExtra("mode") ?: "uinput"
        val x = intent.getIntExtra("x", 360)
        val y = intent.getIntExtra("y", 640)
        // 广播是短生命周期，重活必须离开主线程
        Thread {
            run(mode, x, y)
        }.apply { name = "debug-input-probe"; start() }
    }

    private fun run(modeName: String, x: Int, y: Int) {
        val root = RootShell(java.io.File("/data/local/tmp"))
        val mode = InputMode.of(modeName) ?: InputMode.AUTO
        Log.i(TAG, "=== 输入通道自检开始 mode=$modeName x=$x y=$y ===")

        // 1) 原生库加载了吗
        Log.i(TAG, "UinputNative.loaded = ${UinputNative.loaded}")

        // 2) 屏幕尺寸
        val size = root.screenSize()
        Log.i(TAG, "屏幕尺寸 = ${size.first}x${size.second}")

        // 3) 走一遍真正的通道选择（与线上同一条代码路径）
        val channels = com.vmharvest.agent.engine.InputChannels(root) { Log.i(TAG, "  $it") }
        val active = channels.connect(mode)
        Log.i(TAG, "选中通道 = $active")

        // 4) 实际注入
        val ok = channels.tap(x, y)
        Log.i(TAG, "注入 tap($x,$y) 结果 = $ok")

        // 5) 汇报 uinput 的具体状态（即使没被选中，也要说清为什么）
        probeUinputDirectly(root, size.first, size.second)

        channels.close()
        Log.i(TAG, "=== 自检结束 ===")
    }

    /**
     * 不管通道选没选中 uinput，都单独试一次，把真实的 errno 打出来。
     * 这样"为什么没走 uinput"永远有答案，而不是只看到一句"不可用"。
     */
    private fun probeUinputDirectly(root: RootShell, width: Int, height: Int) {
        val channel = UinputInputChannel(root, width, height)
        val available = channel.isAvailable()
        Log.i(TAG, "uinput isAvailable = $available，原因 = ${channel.lastError.ifBlank { "-" }}")
        if (!available) return

        val connected = channel.connect()
        Log.i(TAG, "uinput connect = $connected，原因 = ${channel.lastError.ifBlank { "-" }}")
        if (!connected) return

        val tapped = channel.tap(360, 640)
        Log.i(TAG, "uinput tap(360,640) = $tapped")
        channel.close()
        Log.i(TAG, "uinput 设备已销毁")
    }
}
