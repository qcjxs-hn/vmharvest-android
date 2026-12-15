package com.vmharvest.agent

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 脚本热更新：从静态目录拉脚本，校验后原子替换，不需要重装 app。
 *
 * 协议见 `docs/script-sync-protocol.md`。要点：
 * - 只以 `latest.json` 为入口，schema 不认识就整次忽略（向前兼容）
 * - 全部文件校验通过后才一次性替换，绝不出现"换到一半"的状态
 * - 任一步失败，旧脚本继续有效
 * - 正在执行任务时不更新（报 busy），否则会把正在跑的分类换掉
 *
 * 采集引擎只通过 [ScriptStore.current] 读脚本，不关心版本和来源。
 */
class UpdateClient(
    private val baseUrl: String,
    private val gameKey: String,
    private val appVersionCode: Int,
    private val store: ScriptStore,
    private val log: (String) -> Unit = {},
) {

    companion object {
        private const val TAG = "vmharvest-update"
        private const val TIMEOUT_MS = 20_000
        private const val PROTOCOL_SCHEMA = 1
        private const val MAX_FILE_BYTES = 8 * 1024 * 1024
        private const val MAX_FILES = 32

        /**
         * 模型文件（`models/` 前缀）的单独上限。
         *
         * **必须和 studio 的 `ModelSetting.MAX_MODEL_BYTES` 一致**——
         * studio 放行而这里拒绝，用户看到的就是一次莫名其妙的同步失败。
         */
        private const val MAX_MODEL_BYTES = 32 * 1024 * 1024

        /** 模型文件单独的名额，不占脚本那 32 个。 */
        private const val MAX_MODEL_FILES = 16

        /** 发布清单里模型文件的路径前缀（见 `docs/req-model-distribution.md`）。 */
        private const val MODEL_PREFIX = "models/"

        fun isModelPath(path: String): Boolean = path.startsWith(MODEL_PREFIX)

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    enum class Outcome { UPDATED, UP_TO_DATE, SKIPPED_BUSY, FAILED }

    data class Result(
        val outcome: Outcome,
        val version: String = "",
        val errorCode: String = "",
        val message: String = "",
        /** 本次真正落盘的模型文件名（相对 `models/`）；空 = 没动模型。 */
        val models: List<String> = emptyList(),
    )

    /**
     * 检查并应用更新。
     * @param busy 正在执行任务时为 true——脚本会被采集引擎并发读取，不允许中途替换。
     */
    fun checkAndApply(busy: Boolean = false): Result = synchronized(store.updateLock) {
        checkAndApplyLocked(busy)
    }

    private fun checkAndApplyLocked(busy: Boolean): Result {
        require(store.gameKey == gameKey) { "更新目标与脚本目录不一致" }
        if (busy) return Result(Outcome.SKIPPED_BUSY, errorCode = "busy", message = "有任务在执行，本轮跳过")

        val latestText = try {
            readLatest()
        } catch (t: Throwable) {
            // 断网、404 都当"还没有更新"，静默重试
            Log.i(TAG, "拉取 latest.json 失败：${t.message}")
            return Result(Outcome.FAILED, errorCode = "download_failed", message = "拉取 latest.json 失败：${t.message}")
        }

        val latest = try {
            JSONObject(latestText)
        } catch (t: Throwable) {
            return Result(Outcome.FAILED, errorCode = "schema_unsupported", message = "latest.json 不是合法 JSON")
        }

        if (latest.optInt("schema", -1) != PROTOCOL_SCHEMA) {
            return Result(Outcome.FAILED, errorCode = "schema_unsupported",
                message = "不认识的协议版本 ${latest.opt("schema")}")
        }
        val version = latest.optString("version", "").trim()
        if (!version.matches(VERSION)) {
            return Result(Outcome.FAILED, errorCode = "schema_unsupported", message = "版本号不合法：$version")
        }
        val remoteGame = latest.optString("game_key", "").trim()
        if (remoteGame != gameKey) {
            return Result(Outcome.FAILED, errorCode = "game_mismatch",
                message = "game_key 不匹配：期望 $gameKey，实际 $remoteGame")
        }
        if (latest.optInt("min_app_version", 0) > appVersionCode) {
            return Result(Outcome.FAILED, errorCode = "app_too_old",
                message = "脚本要求 app versionCode ≥ ${latest.optInt("min_app_version")}")
        }
        if (version == store.currentVersion() && runCatching {
                GameScripts.describe(gameKey, store.currentJson() ?: error("缺少 flow.json"))
            }.isSuccess) {
            return Result(Outcome.UP_TO_DATE, version = version)
        }

        val files = latest.optJSONArray("files") ?: return Result(
            Outcome.FAILED, errorCode = "schema_unsupported", message = "latest.json 缺少 files")
        if (files.length() == 0 || files.length() > MAX_FILES) {
            return Result(Outcome.FAILED, errorCode = "schema_unsupported", message = "files 数量非法")
        }

        // 先全部下到 staging，任何一个不对就整次作废
        val staging = store.newStaging(version)
        val manifest = JSONObject()
        // 模型文件单独落盘、单独提交：它们不属于 ScriptStore，是 required=false 的
        // 可选内容，任何失败都只降级成"这台设备没有模型"。
        val modelEntries = (0 until files.length()).mapNotNull { files.optJSONObject(it) }
            .filter { isModelPath(it.optString("path", "")) }
            .take(MAX_MODEL_FILES)
        try {
            for (i in 0 until files.length()) {
                val item = files.getJSONObject(i)
                val path = item.optString("path", "")
                val required = item.optBoolean("required", true)
                if (!isSafeRelativePath(path)) {
                    if (required) throw IllegalArgumentException("非法路径：$path")
                    log("跳过非法路径：$path")
                    continue
                }
                // 模型文件不进脚本 staging：它们落在 <app 私有目录>/models/
                if (isModelPath(path)) continue
                if (!path.endsWith(".json") && !path.endsWith(".png") &&
                    !path.matches(Regex("python_flows/[a-z][a-z0-9_]{0,47}\\.py"))) {
                    if (required) return Result(Outcome.FAILED, errorCode = "schema_unsupported",
                        message = "Android 普通流程不支持文件 $path")
                    continue
                }
                // 下载路径必须和 latestUrl() 的布局一致：
                // 按游戏分目录时是 `{base}/{gameKey}/{version}/{path}`，
                // 老布局才是 `{base}/{version}/{path}`。
                // 之前这里写死成老布局，导致 latest.json 拉到了、flow.json 却 404。
                val url = fileUrl(version, path)
                val bytes = try {
                    getBytes(url, MAX_FILE_BYTES)
                } catch (t: Throwable) {
                    if (required) {
                        return Result(Outcome.FAILED, errorCode = "download_failed",
                            message = "下载 $path 失败：${t.message}")
                    }
                    log("可选文件 $path 下载失败：${t.message}")
                    continue
                }
                val declaredSize = item.optLong("size", -1)
                val declaredSha = item.optString("sha256", "")
                if (bytes.size.toLong() != declaredSize || sha256(bytes) != declaredSha) {
                    if (required) {
                        return Result(Outcome.FAILED, errorCode = "verify_failed",
                            message = "$path 校验不符（size=${bytes.size}/$declaredSize）")
                    }
                    log("可选文件 $path 校验不符，跳过")
                    continue
                }
                val target = File(staging, path)
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
                manifest.put(path, declaredSha)
            }

            // 至少要有一个 flow.json 才算有效发布
            if (!File(staging, "flow.json").isFile) {
                return Result(Outcome.FAILED, errorCode = "schema_unsupported", message = "发布包里没有 flow.json")
            }
            try {
                val main = JSONObject(File(staging, "flow.json").readText())
                val game = GameScripts.describe(gameKey, main)
                PythonFlowPackage.verify(staging, main, manifest)
                File(staging, "flows").listFiles().orEmpty().filter { it.extension == "json" }.forEach {
                    require(GameScripts.describe(gameKey, JSONObject(it.readText())) == game) {
                        "附属流程 ${it.name} 的游戏目标不一致"
                    }
                }
            } catch (e: Exception) {
                return Result(Outcome.FAILED, errorCode = "invalid_script", message = e.message.orEmpty())
            }
            store.commit(staging, version, manifest)
            log("脚本已更新到 $version")
            // 脚本提交成功后再动模型：模型失败 **不影响** 脚本（需求书 §5.3）
            val fetched = syncModels(modelEntries, version)
            return Result(Outcome.UPDATED, version = version, models = fetched)
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * 模型落点：`<app 私有目录>/models/`，和 `scripts/` 平级。
     *
     * `store.root` 是 `scripts/<gameKey>`，所以要退两层（`root.parentFile`
     * 是 `scripts/`，直接用会变成 `scripts/models`）。
     */
    fun modelsDir(): File = File(store.scriptsDir.parentFile, "models")

    /**
     * 把模型拉到 [modelsDir]，全部校验通过才整体替换。
     *
     * 和脚本一样的原子性保证：任何一步失败，旧模型继续有效。
     *
     * 注意：当前 APK **没有本地 ONNX 推理**（见 `VisionClient.requireRemote`），
     * 所以这些模型暂时不会被使用。这里仍然下载，是为了让协议和 exe 对称，
     * 等接上运行时就能直接用，不用再改协议。
     */
    private fun syncModels(entries: List<JSONObject>, version: String): List<String> {
        if (entries.isEmpty()) return emptyList()
        val target = modelsDir()
        val staging = File(target.parentFile, "models.staging-$version")
        staging.deleteRecursively()
        staging.mkdirs()
        val fetched = ArrayList<String>()
        try {
            for (item in entries) {
                val path = item.optString("path", "")
                val name = path.removePrefix(MODEL_PREFIX)
                if (!isSafeRelativePath(name) || name.contains('/')) {
                    log("跳过非法模型路径：$path")
                    continue
                }
                val bytes = try {
                    getBytes(fileUrl(version, path), MAX_MODEL_BYTES)
                } catch (t: Throwable) {
                    log("模型 $path 下载失败（保留旧模型）：${t.message}")
                    continue
                }
                if (bytes.size.toLong() != item.optLong("size", -1) ||
                    sha256(bytes) != item.optString("sha256", "")
                ) {
                    log("模型 $path 校验不符（保留旧模型）")
                    continue
                }
                File(staging, name).writeBytes(bytes)
                fetched.add(name)
            }
            if (fetched.isEmpty()) {
                log("没有可用的模型文件，保留设备上已有的模型")
                return emptyList()
            }
            // 旧目录先备份再就位，失败回滚（和 ScriptStore.commit 同样的做法）
            val backup = File(target.parentFile, "models.old-$version")
            backup.deleteRecursively()
            val hadOld = target.isDirectory
            if (hadOld && !target.renameTo(backup)) {
                log("模型备份失败，保留旧模型")
                return emptyList()
            }
            if (!staging.renameTo(target)) {
                if (hadOld) backup.renameTo(target)
                log("模型提交失败，已回滚")
                return emptyList()
            }
            backup.deleteRecursively()
            log("模型已更新：${fetched.size} 个文件（$version）")
            return fetched
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * 发布根目录。
     *
     * 协议 §1 规定布局是 `{根}/releases/latest.json`，所以 baseUrl 有两条写法都要支持：
     * - 用户填 `http://host:port`            → 自动补 `/releases`
     * - 用户填 `http://host:port/releases`   → 原样使用
     */
    private fun releasesBase(): String {
        val trimmed = baseUrl.trimEnd('/')
        return if (trimmed.endsWith("/releases")) trimmed else "$trimmed/releases"
    }

    /** 服务端是否支持按游戏分目录（探测一次后记住，避免每次同步多打一个请求）。 */
    private var perGameLayout: Boolean? = null

    /**
     * 文件下载地址。布局必须和 [latestUrl] 保持同一套，否则会出现
     * "latest.json 拉到了、文件 404"的情况（实际遇到过）。
     */
    private fun fileUrl(version: String, path: String): String =
        if (perGameLayout == true) "${releasesBase()}/$gameKey/$version/$path"
        else "${releasesBase()}/$version/$path"

    /**
     * 按游戏分目录：`{根}/releases/<gameKey>/latest.json`。
     *
     * 一个端口可以同时服务任意多个游戏——每个游戏自己一份 latest.json，互不覆盖。
     * 老服务端只提供 `releases/latest.json`，探测失败后回退到旧地址。
     */
    private fun readLatest(): String {
        val base = releasesBase()
        val perGame = "$base/$gameKey/latest.json"
        return try {
            get(perGame).also { perGameLayout = true }
        } catch (e: HttpFailure) {
            if (e.code != 404 && e.code != 410) throw e
            perGameLayout = false
            get("$base/latest.json")
        }
    }

    private class HttpFailure(val code: Int) : java.io.IOException("HTTP $code")

    private fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 200) return false
        if (path.split('/').any { it.isEmpty() || it.startsWith(".") } || path.contains('\\')) return false
        return path.matches(Regex("[A-Za-z0-9_./-]+"))
    }

    private fun get(path: String): String = String(getBytes(path, 2 * 1024 * 1024), Charsets.UTF_8)

    private fun getBytes(url: String, limit: Int): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Cache-Control", "no-store")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw HttpFailure(code)
            val stream = connection.inputStream
            val buffer = ByteArray(64 * 1024)
            val out = java.io.ByteArrayOutputStream()
            stream.use {
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > limit) throw IllegalStateException("文件超过 ${limit} 字节上限")
                }
            }
            return out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
}
