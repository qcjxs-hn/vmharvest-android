package com.vmharvest.agent

import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 手机端的调度器客户端。
 *
 * 协议对齐 Capture-Dispatcher 的 `/internal/mobile`（不是 `/internal/workers`）：
 *
 * ```
 * POST /devices/{id}/heartbeat   上报会话/阶段，返回 active_task、cancel_requested
 * POST /devices/{id}/claim       领单，返回 task_id、run_token、config、capture_options
 * POST /devices/{id}/tasks/{t}/manifest   交图片清单 + 结果
 * POST /devices/{id}/tasks/{t}/images/{n} 上传图片（旧中转模式）
 * POST /devices/{id}/tasks/{t}/complete   确认终态
 * ```
 *
 * 鉴权只用一个 `Authorization: Bearer <device_token>`。token 是控制台
 * 为该设备生成的，跟 worker 注册用的 `CAPTURE_DISPATCHER_WORKER_TOKEN` 是两回事。
 *
 * 会话 id 必须是 `[a-f0-9]{32}`——uuid 带横线的写法调度器会直接 400。
 */
class DispatcherClient(
    private val baseUrl: String,
    private val deviceId: String,
    private val deviceToken: String,
    private val sessionId: String,
    private val log: (String) -> Unit = {},
) {

    companion object {
        private const val TAG = "vmharvest-dispatch"
        private const val TIMEOUT_MS = 30_000

        /** 会话 id：必须是 32 位小写十六进制。 */
        fun newSessionId(deviceId: String): String {
            val raw = "$deviceId:${System.currentTimeMillis()}:${android.os.Process.myPid()}"
            return MessageDigest.getInstance("MD5")
                .digest(raw.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        /** 清单里的 sha256 字段。 */
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun scopeOf(baseUrl: String, deviceId: String, sessionId: String) =
            sha256(listOf(baseUrl.trimEnd('/'), deviceId, sessionId).joinToString("\n").toByteArray())
    }

    data class Claim(
        val taskId: String,
        val runToken: String,
        val config: JSONObject,
        val captureOptions: JSONObject,
        val gameId: Int,
        val cancelRequested: Boolean = false,
        val captureOnly: Boolean = false,
    )

    class DispatchException(message: String, val httpStatus: Int = 0) : Exception(message)

    val scope: String get() = scopeOf(baseUrl, deviceId, sessionId)
    fun journalId(taskId: String, runToken: String) = sha256("$scope/$taskId/$runToken".toByteArray())

    private fun url(path: String): String =
        baseUrl.trimEnd('/') + "/devices/" + java.net.URLEncoder.encode(deviceId, "UTF-8") + path

    private fun request(method: String, path: String, body: String? = null, runToken: String = ""): String {
        val connection = (URL(url(path)).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $deviceToken")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-store")
            if (runToken.isNotEmpty()) setRequestProperty("X-Run-Token", runToken)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                ByteArrayOutputStream().also { input.copyTo(it) }.toString("UTF-8")
            } ?: ""
            if (code !in 200..299) {
                val message = runCatching { JSONObject(text).optString("message") }.getOrDefault(text)
                throw DispatchException("HTTP $code $message", code)
            }
            // 统一包络 {code,message,data}；code 非 0 也等于失败
            val parsed = JSONObject(text)
            val bizCode = parsed.optInt("code", -1)
            if (bizCode != 0 && bizCode != 200) {
                throw DispatchException("code=$bizCode ${parsed.optString("message")}")
            }
            return text
        } finally {
            connection.disconnect()
        }
    }

    private fun dataOf(json: String): JSONObject? {
        val parsed = JSONObject(json)
        val value = parsed.opt("data")
        return value as? JSONObject
    }

    /** 心跳。返回 {activeTask, cancelRequested}。 */
    fun heartbeat(stage: String, ready: Boolean, taskId: String = ""): Pair<String?, Boolean> {
        val payload = JSONObject().apply {
            put("session_id", sessionId)
            put("script_version", "android-agent")
            put("ready", ready)
            if (stage.isNotEmpty()) put("stage", stage)
            if (taskId.isNotEmpty()) put("task_id", taskId)
        }
        val data = dataOf(request("POST", "/heartbeat", payload.toString())) ?: throw DispatchException("心跳回执缺少 data")
        // 注意：data.optString("active_task") 对 JSON null 会返回字符串 "null"，
        // 直接当任务号用会把"没有任务"误判成"有任务"。
        val active = (data.opt("active_task") as? String)?.takeIf { it.isNotBlank() }
        return active to data.optBoolean("cancel_requested")
    }

    /** 领单。没有任务返回 null。 */
    fun claim(): Claim? {
        val payload = JSONObject().apply { put("session_id", sessionId) }.toString()
        val data = dataOf(request("POST", "/claim", payload)) ?: return null
        val taskId = data.optString("task_id")
        if (taskId.isBlank()) return null
        return Claim(
            taskId = taskId,
            runToken = data.optString("run_token"),
            config = data.optJSONObject("config") ?: JSONObject(),
            captureOptions = data.optJSONObject("capture_options") ?: JSONObject(),
            gameId = data.optInt("game_id", 0),
            cancelRequested = data.optBoolean("cancel_requested"),
            captureOnly = data.optJSONObject("capabilities")?.optBoolean("capture_only") == true,
        )
    }

    private fun loginRequest(claim: Claim, challenge: String, action: String, remaining: Long? = null): JSONObject {
        val body = JSONObject().put("session_id", sessionId).put("challenge_id", challenge)
        if (remaining != null) body.put("remaining_ms", remaining)
        val task = java.net.URLEncoder.encode(claim.taskId, "UTF-8")
        return dataOf(request("POST", "/tasks/$task/$action", body.toString(), claim.runToken))
            ?: throw DispatchException("验证码回执缺少 data")
    }

    fun loginChallenge(claim: Claim, challenge: String, remainingMs: Long) =
        loginRequest(claim, challenge, "login-challenge", remainingMs)
    fun loginCode(claim: Claim, challenge: String) = loginRequest(claim, challenge, "login-code")
    fun closeLoginCode(claim: Claim, challenge: String) = loginRequest(claim, challenge, "login-close")

    /** 上传清单。返回缺失的文件名（旧中转模式需要补传）。 */
    fun manifest(taskId: String, runToken: String, payload: JSONObject): List<String> {
        val data = dataOf(request("POST", "/tasks/$taskId/manifest", payload.toString(), runToken))
        val missing = data?.optJSONArray("missing") ?: throw DispatchException("清单回执缺少 missing")
        return (0 until missing.length()).map { missing.optString(it) }
    }

    fun uploadObject(taskId: String, runToken: String, name: String, file: File) {
        val path = "/tasks/$taskId"
        val grant = dataOf(request("POST", "$path/upload-credentials", JSONObject().put("path", name).toString(), runToken))
            ?: throw DispatchException("缺少单图上传凭据")
        val key = grant.optString("key")
        val md5 = grant.optString("content_md5")
        val target = URL(grant.optString("upload_url"))
        check(target.protocol == "https" && target.userInfo == null && target.host.isNotEmpty() &&
            key.isNotBlank() && grant.optString("path") == name && grant.optString("content_type") == "image/png" &&
            md5.matches(Regex("[A-Za-z0-9+/]{22}=="))) { "图片上传授权无效" }
        val connection = (target.openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            instanceFollowRedirects = false
            connectTimeout = TIMEOUT_MS
            readTimeout = 120_000
            setRequestProperty("Content-Type", "image/png")
            setRequestProperty("Content-MD5", md5)
            if (grant.optJSONObject("headers")?.optString("x-oss-object-acl") == "private")
                setRequestProperty("x-oss-object-acl", "private")
            setFixedLengthStreamingMode(file.length())
            doOutput = true
        }
        try {
            connection.outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
            val code = connection.responseCode
            if (code !in 200..299) throw DispatchException("上传 $name 失败：HTTP $code", code)
        } finally {
            connection.disconnect()
        }
        val verified = dataOf(request("POST", "$path/images/$name/confirm", "{}", runToken))
        if (verified?.optString("path") != name || verified.optString("key") != key)
            throw DispatchException("服务端图片回执不匹配：$name")
    }

    fun complete(taskId: String, runToken: String, payload: JSONObject = JSONObject()): JSONObject {
        val result = dataOf(request("POST", "/tasks/$taskId/complete", payload.toString(), runToken))
        if (result == null || result.optString("task_id") != taskId ||
            result.optString("status") !in setOf("done", "failed", "cancelled"))
            throw DispatchException("未收到本任务的终态回执")
        return result
    }

    fun confirmCleanup(taskId: String, runToken: String): JSONObject {
        val payload = JSONObject().put("logout_completed", true).put("credentials_cleared", true)
        val result = dataOf(request("POST", "/tasks/$taskId/cleanup", payload.toString(), runToken))
        check(result != null && result.optString("task_id") == taskId &&
            result.optBoolean("cleanup_reported") && result.optString("cleanup_status") == "success" &&
            result.optBoolean("logout_completed") && result.optBoolean("credentials_cleared")) { "未收到清理回执" }
        return result
    }
}
