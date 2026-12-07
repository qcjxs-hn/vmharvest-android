package com.vmharvest.agent.engine

/**
 * 输入通道：一次点击/滑动/按键怎么送到设备。
 *
 * 为什么要有这层：`su -c 'input tap x y'` 每次都要起进程（100~300ms），
 * 一个采集流程几十上百次点击就是十几秒；uinput 通道写事件是内存操作，
 * 毫秒级。但 uinput 依赖内核、大部分真机拿不到，所以做成可切换的多实现。
 *
 * 选择规则（由脚本 `input.mode` 指定，app 按脚本选）：
 * - `shell`  只用 `input` 命令（最稳，永远可用）
 * - `uinput` 用虚拟触摸设备
 * - `sendevent` 直接写真实触摸设备节点
 * - `auto`   依次尝试 uinput → sendevent → shell（默认）
 *
 * 任何通道在运行期连续失败达到阈值后自动降级，降级是**单向**的：
 * 一旦退回 shell 就不再往上跳，避免同一个坏通道反复拖慢流程。
 */
interface InputChannel {

    /** 通道名字，日志和界面用。 */
    val name: String

    /** 这次是否真的能干活（探测结果）。 */
    fun isAvailable(): Boolean

    /**
     * 真正建立通道（有副作用的准备工作）。
     *
     * `shell` / `sendevent` 是无状态的，直接返回 true；
     * `uinput` 要在这里建虚拟设备——这一步有副作用（系统里多一个输入设备），
     * 所以不能塞进 [isAvailable]。
     *
     * @return false 表示建不起来，调用方应降级
     */
    fun connect(): Boolean = true

    fun tap(x: Int, y: Int): Boolean
    fun timedTap(x: Int, y: Int, durationMs: Int): Boolean = swipe(x, y, x, y, durationMs)

    fun longPress(x: Int, y: Int, durationMs: Int): Boolean

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean

    /** 按键（键名或键码）。`sendevent` / `uinput` 走虚拟键盘，shell 走 keyevent。 */
    fun key(code: String): Boolean

    fun keyCode(code: Int): Boolean

    fun inputText(text: String): Boolean

    /** 释放本通道占用的资源（uinput 需要关设备）。 */
    fun close() {}
}

/**
 * 通道类型。脚本 `input.mode` 的值直接对应 [wire]。
 */
enum class InputMode(val wire: String) {
    /** 只用 `input` 命令。 */
    SHELL("shell"),

    /** `/dev/uinput` 虚拟触摸设备。 */
    UINPUT("uinput"),

    /** 直接写真实触摸设备 `/dev/input/eventN`。 */
    SENDEVENT("sendevent"),

    /** 自动：uinput → sendevent → shell。 */
    AUTO("auto");

    companion object {
        /**
         * 解析脚本里的值。认不出就返回 null（调用方按 AUTO 处理），
         * **不要抛异常**——脚本里多一个不认识的值不该让整个流程起不来。
         *
         * 只认 app 侧的四个词。**不要**把 `send` / `post` 映射进来：
         * 那是 studio `input.mode` 的桌面端取值（SendInput / PostMessage），
         * 和手机注入方式是两回事，硬映射成 shell 等于凭空猜。
         */
        fun of(value: String?): InputMode? = when (value?.trim()?.lowercase()) {
            "shell", "input", "adb" -> SHELL
            "uinput" -> UINPUT
            "sendevent", "evdev" -> SENDEVENT
            "auto", "" -> AUTO
            else -> null
        }

        /** studio 桌面端的取值，出现在这里说明是 `input.mode` 而不是 `input.android.mode`。 */
        internal fun isDesktopOnly(value: String?): Boolean =
            value?.trim()?.lowercase() in setOf("send", "post", "key-send", "key-post")
    }
}
