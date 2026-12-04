package com.vmharvest.agent.engine

/**
 * `/dev/uinput` 的原生桥。
 *
 * ## 为什么必须走 JNI
 *
 * 两道墙，都在实测中确认过（MuMu / Android 12，2026-12）：
 *
 * 1. **权限**：`/dev/uinput` 是 `root:3011 0660`（uhid 组），而 app 进程的组是
 *    `3003 9997 20046 50046`——不含 3011，app 自己 open 一定失败。
 * 2. **ioctl 够不着**：Java 层唯一可能出现 ioctl 的地方是
 *    `libcore.io.Libcore.os`，但它实际是 `BlockGuardOs`，**没有 ioctl 方法**
 *    （已用 app_process 实跑确认）。公开 API 里也没有。
 *
 * 所以只能在原生层 open + ioctl。原生层本身不假设自己有权：
 * open 失败就把 errno 原样返回，由调用方决定降级。
 */
internal object UinputNative {

    /** 原生库是否加载成功。加载失败时所有调用都返回失败，不抛异常。 */
    val loaded: Boolean = runCatching {
        System.loadLibrary("uinput_touch")
        true
    }.getOrDefault(false)

    /**
     * 建虚拟触摸设备。
     *
     * @param width 触摸屏的坐标上限（通常等于屏幕宽度的像素数）
     * @param height 同上，高度
     * @return fd（>=0）成功；<0 时是 `-errno`
     */
    external fun open(width: Int, height: Int): Int

    external fun close(fd: Int)

    external fun tap(fd: Int, x: Int, y: Int): Boolean

    external fun longPress(fd: Int, x: Int, y: Int, durationMs: Int): Boolean

    external fun swipe(fd: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean

    /** 把 errno 数值翻译成可读原因，日志里用。 */
    fun describe(err: Int): String {
        if (err >= 0) return "ok"
        val code = -err
        return when (code) {
            1 -> "EPERM(1) 权限不足"
            2 -> "ENOENT(2) /dev/uinput 不存在"
            13 -> "EACCES(13) 无权访问该节点"
            16 -> "EBUSY(16) 设备忙"
            19 -> "ENODEV(19) 内核没注册 uinput"
            22 -> "EINVAL(22) 参数被拒绝（setup 不被支持）"
            else -> "errno=$code"
        }
    }
}
