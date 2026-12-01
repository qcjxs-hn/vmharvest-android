package com.vmharvest.agent

import android.util.Log
import com.vmharvest.agent.engine.Script
import org.json.JSONObject
import java.io.File

/**
 * 脚本落盘。采集引擎唯一的读取入口。
 *
 * 目录结构（`scripts/<gameKey>/`）：
 * ```
 * flow.json     当前生效的脚本
 * .version      当前版本号
 * .manifest     全部文件的 sha256，用于自检
 * ```
 *
 * **原子性**：staging 与正式目录是**同级**（`scripts/<gameKey>.staging-<version>`），
 * 提交时先 rename 旧目录作备份、再 rename staging 就位。任何时刻采集引擎读到的
 * `flow.json` 要么是完整旧版、要么是完整新版，不会读到半个文件。
 *
 * 踩过的坑：曾经把 staging 放进正式目录内部，`renameTo` 会把正在使用的目录整块挪走，
 * 导致 "迁移暂存目录失败"。所以 staging 必须在同级。
 */
class ScriptStore(filesDir: File, val gameKey: String) {

    companion object {
        private const val TAG = "vmharvest-script"
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }

    /** 正式目录：`scripts/<gameKey>` */
    val root: File = File(File(filesDir, "scripts"), gameKey)

    /** 临时 staging 目录的父目录，和 root 同级 */
    val scriptsDir: File = File(filesDir, "scripts")

    init {
        require(GameScripts.validKey(gameKey)) { "无效的脚本目录标识" }
    }

    internal val ioLock: Any get() = locks.getOrPut(root.absolutePath) { Any() }
    internal val updateLock: Any get() = locks.getOrPut(root.absolutePath + "/.update") { Any() }

    fun currentVersion(): String {
        val file = File(root, ".version")
        return if (file.isFile) file.readText().trim() else ""
    }

    /** 当前脚本原文；还没推送过就返回 null。 */
    fun current(): String? {
        val file = File(root, "flow.json")
        return if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    /** 当前脚本解析后的对象，便于引擎取 keymap / blocks / flows。 */
    fun currentJson(): JSONObject? = current()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * 可选附属文件原文（`failure.json` / `launch.json`）。
     *
     * 这两个文件是**可选增强**：不存在、读不动都只返回 null，调用方退回
     * `flow.json` 里的同名段。任何问题都不能让采集起不来。
     */
    fun sidecar(name: String): String? {
        val file = File(root, name)
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }
            .onFailure { Log.w(TAG, "$name 读取失败，已忽略：${it.message}") }
            .getOrNull()
    }

    /**
     * 一次性读齐三份文件并解析成 [Script]。
     *
     * **一次任务只读这一下**，全程用返回的同一个对象——脚本可能在任务执行中
     * 被原子替换，中途再读会拿到另一个版本。
     */
    fun loadScript(): Script? {
        val flow = current() ?: return null
        GameScripts.describe(gameKey, JSONObject(flow))
        return Script.parse(
            flowText = flow,
            failureText = sidecar("failure.json"),
            launchText = sidecar("launch.json"),
            // 按键表：studio 会额外导出 keymap.<game>.json
            keymapText = sidecar("keymap.$gameKey.json"),
        )
    }

    /**
     * 脚本里指定的 OCR 模式（推送即生效）。
     *
     * 对应配置端 `flow.json` 的 `ocr` 段，与电脑端 `OcrSettings.from_flow` 同一契约：
     *
     * ```json
     * "ocr": { "mode": "builtin|remote|off",
     *          "remote_url": "http://host:8000",
     *          "timeout_ms": 30000, "min_score": 0.5 }
     * ```
     *
     * 脚本没写这一段就返回 null，调用方应退回 [AppConfig.ocrUrl] 且不擅自开启。
     */
    fun scriptOcr(): JSONObject? {
        val section = currentJson()?.optJSONObject("ocr") ?: return null
        val mode = section.optString("mode").trim().lowercase()
        if (mode !in setOf("builtin", "remote", "off")) {
            // 兼容更简单的写法 {"enabled": true}
            if (!section.has("enabled")) return null
        }
        return section
    }

    /** 脚本指定的远程 OCR 地址；没写就用传入的兜底地址。 */
    fun scriptOcrUrl(fallback: String): String {
        val section = scriptOcr() ?: return fallback
        val url = section.optString("remote_url").trim().trimEnd('/')
        return url.ifBlank { fallback }
    }

    /** 脚本是否要求使用手机内置 OCR（离线）。 */
    fun scriptWantsBuiltinOcr(): Boolean =
        scriptOcr()?.optString("mode")?.trim()?.lowercase() == "builtin"


    /** 新建一个同级 staging 目录并清空旧残留。 */
    fun newStaging(version: String): File {
        val dir = File(scriptsDir, "$gameKey.staging-$version")
        dir.deleteRecursively()
        if (!dir.mkdirs()) throw IllegalStateException("无法创建暂存目录：$dir")
        return dir
    }

    /**
     * 把已校验的暂存目录提交为生效版本。
     *
     * 旧目录 → 备份 → staging 就位 → 写 version/manifest → 删备份。
     * 任一步失败都回滚到旧版本，保证"始终有一个可用脚本"。
     */
    fun commit(staging: File, version: String, manifest: JSONObject): Unit = synchronized(ioLock) {
        require(staging.parentFile == scriptsDir) { "staging 必须与正式目录同级：${staging.parent}" }
        val backup = File(scriptsDir, "$gameKey.old-${System.currentTimeMillis()}")
        val hadOld = root.list()?.isNotEmpty() == true

        if (!hadOld && root.exists() && !root.delete()) throw IllegalStateException("无法替换空脚本目录")
        if (hadOld && !root.renameTo(backup)) {
            throw IllegalStateException("备份旧脚本失败")
        }
        try {
            if (!staging.renameTo(root)) throw IllegalStateException("暂存目录就位失败")
            root.mkdirs()
            File(root, ".version").writeText(version)
            File(root, ".manifest").writeText(manifest.toString())
            backup.deleteRecursively()
            Log.i(TAG, "脚本已提交：$version（${manifest.length()} 个文件）")
        } catch (t: Throwable) {
            // 回滚：清掉半成品，把备份改回来
            root.deleteRecursively()
            if (hadOld && backup.isDirectory) {
                backup.renameTo(root)
                Log.w(TAG, "提交失败，已回滚（当前版本 ${currentVersion()}）：${t.message}")
            }
            throw t
        }
        Unit
    }
}
