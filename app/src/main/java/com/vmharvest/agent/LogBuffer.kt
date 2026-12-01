package com.vmharvest.agent

/**
 * 运行日志的共享缓冲。
 *
 * 放在进程级单例里而不是某个 Activity 的字段：界面重建（旋屏、系统回收后重进）
 * 时日志不丢。
 */
object LogBuffer {

    private const val MAX_CHARS = 40_000

    private val buffer = StringBuilder()

    fun append(line: String) {
        synchronized(buffer) {
            buffer.append(line).append('\n')
            if (buffer.length > MAX_CHARS) buffer.delete(0, buffer.length - MAX_CHARS)
        }
    }

    fun text(): String = synchronized(buffer) { buffer.toString() }

    fun clear() {
        synchronized(buffer) { buffer.clear() }
    }
}
