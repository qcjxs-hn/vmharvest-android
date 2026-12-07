package com.vmharvest.agent

import java.io.File

/** Device-free transport probe, invoked only by check_delivery_gateway.py. */
fun main(args: Array<String>) {
    val (base, device, root, mode, category) = args.toList()
    val client = DispatcherClient(base, device, "offline-device-token-" + device.removePrefix("qa-"), "a".repeat(32))
    val finalizer = ClaimFinalizer(File(root), client)
    if (mode == "confirm" || mode == "confirm-retry") {
        check(finalizer.pending() == category)
        check(runCatching { finalizer.confirm("unrelated") }.isFailure)
        check(ClaimFinalizer(File(root), client).pending() == category)
        if (mode == "confirm-retry") {
            check(runCatching { finalizer.confirm(category) }.isFailure)
            check(ClaimFinalizer(File(root), client).recover()?.optString("cleanup_status") == "success")
        } else finalizer.confirm(category)
        check(finalizer.pending() == null)
        return
    }
    val claim = checkNotNull(client.claim())
    val conflict = runCatching { client.heartbeat("idle", true) }.exceptionOrNull() as DispatcherClient.DispatchException
    check(conflict.httpStatus == 409 && conflict.message == "HTTP 409 active_task_recovery_required")
    check(client.claim()?.runToken == claim.runToken)
    val cancel = ClaimCancellation(claim.taskId, claim.cancelRequested)
    cancel.observe("stale-claim" to true)
    check(!cancel.cancelled)
    val dir = File(root, claim.taskId)
    val capture = ClaimDelivery(dir, claim)
    check(capture.photos.mkdirs())
    val samples = when (mode) {
        "empty" -> emptyList()
        "series" -> listOf("bag_10.png", "bag_2.png", "bag_3.png")
        "upload" -> listOf("screen-1.png", "screen-2.png")
        "published" -> listOf("02_inventory.png", "05_pets.png", "07_appearance.png", "12_welfare.png",
            "01_role_info.png", "unmapped-fixture.png", "task_failure.png")
        else -> listOf("screen-1.png")
    }
    for (name in samples) {
        File(root, if (mode == "series") name else "fixture.png").copyTo(File(capture.photos, name))
        capture.record(name, if (mode == "published") "" else category)
    }
    if (mode == "series") {
        val ocr = OcrEngine()
        val rules = org.json.JSONArray()
        val rule = org.json.JSONObject("""{"fieldKey":"items","fieldName":"物品","source":"bag_{n}.png; bag_2.png",
            "items":{"rows":1,"columns":2,"combine":"all","aggregate":"unique","textBox":[0,500,1000,1000],"filters":[
            {"type":"color","colors":["#ff0000"],"box":[0,0,500,500],"coverage":95,"tolerance":0},
            {"type":"icon","box":[500,0,1000,500],"signature":"","tolerance":0}]}}""")
        rule.getJSONObject("items").getJSONArray("filters").getJSONObject(1).put("signature","00ff00".repeat(64))
        rules.put(rule)
        val count = org.json.JSONObject(rule.toString()).put("fieldKey", "count").put("fieldName", "命中数")
        count.getJSONObject("items").put("aggregate", "count")
        rules.put(count)
        val fields = ResultOcr(rules, ocr)
        for (name in samples + "bag_2.png") fields.onImage(name, capture)
        check(ocr.reads == listOf(10, 2, 2))
    }
    if (mode == "fields" || mode == "retry") {
        val source = File(capture.photos, "screen-1.png")
        val rule = org.json.JSONObject().put("fieldKey", "level").put("fieldName", "等级").put("source", source.name)
        capture.recordField(rule, "0", source)
        if (mode == "fields") capture.recordField(rule.put("fieldKey", "score").put("fieldName", "评分"), null, source)
    }
    if (mode == "interrupted") {
        // The process can die after publishing the PNG but before writing shots.json.
        File(root, "fixture.png").copyTo(File(capture.photos, "01_role_info_02.png"))
        File(capture.photos, "01_role_info_03.png").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "fixture.png").copyTo(File(capture.photos, "unclassified.png"))
    }
    println("RECORDED")
    check(readln() == "continue")
    cancel.observe(client.heartbeat("processing", false, claim.taskId))
    check(cancel.cancelled == (mode == "cancel"))
    val status = when (mode) {
        "success", "upload", "retry", "published", "commit", "series" -> "success"
        else -> "failed"
    }
    val reason = when (mode) {
        "cancel" -> "cancel_requested"
        "interrupted" -> "capture_interrupted"
        "empty" -> "no_shots"
        else -> ""
    }
    ClaimDelivery(dir, claim).prepare(status, reason, ::println)
    if (mode in listOf("retry", "upload", "commit")) {
        check(runCatching { ClaimDelivery(dir, claim).deliver(client, finalizer) {} }.isFailure)
        check(ClaimDelivery(dir, claim).prepared())
        println("RETRY")
        check(readln() == "retry")
    }
    val delivery = ClaimDelivery(dir, claim)
    val result = ClaimFinalizer(File(root), client).recover() ?: delivery.deliver(client, finalizer, ::println)
    check(result.optString("task_id") == claim.taskId)
    check(client.complete(claim.taskId, claim.runToken).optString("status") == result.optString("status"))
    println(result)
}
