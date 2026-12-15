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
    if (mode == "sms") {
        val codes = LoginCodeChannel(claim, client, {}, { Thread.sleep(it) })
        codes.use {
            check(it.current().isEmpty())
            check(it.await(2.0) && it.current() == "123456")
            check(it.await(2.0)) // a consumed code is retained only for this task in memory
        }
        check(codes.current().isEmpty())
    }
    val cancel = ClaimCancellation(claim.taskId, claim.cancelRequested)
    cancel.observe("stale-claim" to true)
    check(!cancel.cancelled)
    val dir = File(root, claim.taskId)
    val capture = ClaimDelivery(dir, claim)
    check(capture.photos.mkdirs())
    val samples = when (mode) {
        "empty" -> emptyList()
        "collage", "series" -> listOf("bag_10.png", "bag_2.png", "bag_3.png")
        "upload" -> listOf("screen-1.png", "screen-2.png")
        "published" -> listOf("02_inventory.png", "05_pets.png", "07_appearance.png", "12_welfare.png",
            "01_role_info.png", "unmapped-fixture.png", "task_failure.png")
        else -> listOf("screen-1.png")
    }
    if (mode == "collage") {
        ImageCollage.register(capture.photos, org.json.JSONObject().put("threshold", 2).put("columns", 2)
            .put("fill", "transparent").put("width", 80))
        for (page in 1..2) {
            val name = "02_inventory_misc_$page.png"
            File(root, "fixture.png").copyTo(File(capture.photos, name))
            capture.record(name, category, group = "其他物品")
        }
    }
    for (name in samples) {
        File(root, if (mode in setOf("series","collage")) name else "fixture.png").copyTo(File(capture.photos, name))
        capture.record(name, if (mode == "published") "" else category, group = if (mode == "collage") "背包" else "")
    }
    if (mode in setOf("series","collage")) {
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
        rules.put(org.json.JSONObject("""{"fieldKey":"card","fieldName":"卡片","source":"bag_{n}.png",
            "items":{"rows":1,"columns":2,"combine":"all","aggregate":"list","separator":" · ",
            "textBoxes":[[0,500,500,1000],[500,500,1000,1000]],"filters":[
            {"type":"text","terms":["续费","续购"],"match":"contains","box":[0,0,500,500]},
            {"type":"text","terms":["可领取"],"match":"exact","box":[500,0,1000,500]}]}}"""))
        val fields = ResultOcr(rules, ocr)
        for (name in samples + "bag_2.png") fields.onImage(name, capture)
        check(ocr.reads == listOf(10, 2, 2))
        val alternatives = org.json.JSONArray()
        val field = org.json.JSONObject("""{"fieldKey":"preferred","fieldName":"等级","kind":"integer",
            "source":"bag_10.png","reference":[40,20],"region":[0,10,10,20],
            "fallbackSources":[{"source":"bag_2.png","region":[10,10,20,20]}]}""")
        alternatives.put(field)
        alternatives.put(org.json.JSONObject(field.toString()).put("fieldKey", "missingSource").put("source", "skip.png"))
        alternatives.put(org.json.JSONObject(field.toString()).put("fieldKey", "unreadableSource")
            .put("region", org.json.JSONArray("[30,0,40,10]")))
        val rankedFields = ResultOcr(alternatives, ocr)
        for (name in samples.reversed()) rankedFields.onImage(name, capture)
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
        "success", "upload", "retry", "published", "commit", "series", "collage" -> "success"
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
