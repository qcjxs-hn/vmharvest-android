package com.vmharvest.agent

import org.json.JSONObject
import java.io.File

/** Private non-backed-up receipt, bound to the dispatcher, device, and authenticated session. */
internal class ClaimFinalizer(private val root: File, private val client: DispatcherClient) {
    private val file = File(root, "claim-receipts/${client.scope}.json")

    private fun read() = if (file.isFile) JSONObject(file.readText()) else null
    private fun save(state: JSONObject) {
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val tmp = File(parent, file.name + ".tmp")
        tmp.outputStream().use { it.write(state.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        java.nio.file.Files.move(tmp.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    fun pending(): String? = read()?.takeIf { it.optString("phase") in setOf("cleanup_pending", "cleanup_confirming") }?.optString("task")

    fun finish(claim: DispatcherClient.Claim, payload: JSONObject): JSONObject {
        val previous = read()
        check(previous == null || previous.optString("task") == claim.taskId && previous.optString("phase") == "completing") { "上一单仍待确认" }
        val state = JSONObject().put("task", claim.taskId).put("token", claim.runToken)
            .put("phase", "completing").put("payload", payload)
        save(state)
        return complete(state)
    }

    fun recover(): JSONObject? {
        val state = read() ?: return null
        return when (state.optString("phase")) {
            "completing" -> complete(state)
            "cleanup_confirming" -> sendConfirmation(state)
            "cleanup_pending" -> null
            else -> error("待确认记录状态无效")
        }
    }

    private fun complete(state: JSONObject): JSONObject {
        val task = state.optString("task")
        val token = state.optString("token")
        val result = client.complete(task, token, state.getJSONObject("payload"))
        if (result.optBoolean("capture_committed") && result.optString("cleanup_status") == "pending" &&
            !result.optBoolean("cleanup_reported")) {
            save(state.put("phase", "cleanup_pending"))
        } else check(file.delete()) { "无法清除已确认的终态记录" }
        File(root, "pending-captures/" + client.journalId(task, token)).deleteRecursively()
        return result
    }

    fun confirm(expectedTaskId: String) {
        val current = checkNotNull(read()) { "当前设备没有待清理任务" }
        check(current.optString("phase") in setOf("cleanup_pending", "cleanup_confirming") && current.optString("task") == expectedTaskId) { "待清理任务已变化" }
        save(current.put("phase", "cleanup_confirming"))
        sendConfirmation(current)
    }

    private fun sendConfirmation(state: JSONObject): JSONObject {
        val confirmed = client.confirmCleanup(state.optString("task"), state.optString("token"))
        check(file.delete()) { "无法清除已确认的清理记录" }
        return confirmed
    }
}
