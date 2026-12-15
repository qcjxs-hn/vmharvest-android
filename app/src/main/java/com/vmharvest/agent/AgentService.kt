package com.vmharvest.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.vmharvest.agent.engine.CaptureEngine
import com.vmharvest.agent.engine.DeviceChannel
import com.vmharvest.agent.engine.InputChannels
import java.io.File

/**
 * 无人值守服务：心跳 + 领单 + 采集 + 脚本自动更新，全在这里跑。
 *
 * 为什么必须是前台服务：
 * 之前心跳和自动更新都挂在 MainActivity 上，**界面一退、进程一被回收就全停了**。
 * 手机装上去以后没人会去点按钮，所以必须让系统知道"这个进程在干正事"——
 * 前台服务 + 常驻通知就是那个凭据。被系统杀掉后 START_STICKY 会尝试拉起。
 *
 * 采集逻辑本身和界面无关：界面只是它的遥控器和显示屏。
 */
class AgentService : Service() {

    companion object {
        const val TAG = "vmharvest-agent"
        const val CHANNEL_ID = "vmharvest-agent"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.vmharvest.agent.START"
        const val ACTION_STOP = "com.vmharvest.agent.STOP"

        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val UPDATE_INTERVAL_MS = 30 * 60 * 1000L
        private const val MIN_SHOT_BYTES = 40 * 1024
        private const val MIN_BRIGHTNESS = 8L
        /** 等游戏进入可采画面最多等多久（这游戏冷启动+加载要 40~90 秒）。 */
        private const val WAIT_RENDER_MS = 60_000L
        /** 选角页每张角色卡的高度（720x1280 实测）。 */
        private const val ROLE_CARD_STEP_PX = 80
        private const val ROLE_CARD_CENTER_X = 560
        /** 脚本没配特征时的兜底：主界面右上角为"背包"。 */
        
        val MHXZX_STEPS = listOf(
            "role_info", "inventory", "inlay", "spirit_box", "pets", "yunlu",
            "appearance", "mount", "companions", "xianyuan", "trade", "welfare",
        )

        @Volatile
        var running: Boolean = false
            private set

        private val claimLock = java.util.concurrent.locks.ReentrantLock()
        @Volatile var taskActive: Boolean = false
            private set
        @Volatile private var retryingClaim = false

        /** 同一把锁覆盖领单、采集、交付和更新会话提交。 */
        internal fun commitSoftwareWhenIdle(root: File, commit: () -> Unit) {
            check(claimLock.tryLock()) { "调度器或采集正在工作，请稍后重试" }
            try {
                val receipts = File(root, "claim-receipts")
                val photos = File(root, "pending-captures")
                check(!taskActive && !retryingClaim &&
                    (!receipts.exists() || receipts.list()?.isEmpty() == true) &&
                    (!photos.exists() || photos.list()?.isEmpty() == true)) { "上单仍在采集、交付或等待清理，请稍后更新" }
                commit()
            } finally { claimLock.unlock() }
        }

        private fun clientFor(config: AppConfig): DispatcherClient {
            check(config.deviceToken.length >= 16) { "设备令牌未设置" }
            return DispatcherClient(config.baseUrl, config.deviceId, config.deviceToken, config.sessionId)
        }

        fun pendingCleanup(context: Context): String? {
            val config = AppConfig(context)
            if (config.deviceToken.length < 16) return null
            return ClaimFinalizer(context.noBackupFilesDir, clientFor(config)).pending()
        }

        fun confirmCleanup(context: Context, expectedTaskId: String, expectedScope: String) {
            claimLock.lock()
            try {
                val client = clientFor(AppConfig(context))
                check(client.scope == expectedScope) { "当前调度器、设备或会话已变化" }
                val owner = ClaimFinalizer(context.noBackupFilesDir, client)
                owner.confirm(expectedTaskId)
                emit("调度器已确认上一单完成清理")
            } finally {
                claimLock.unlock()
            }
        }

        @Volatile
        var lastStatus: String = ""
            private set

        /** 界面订阅用：服务把状态推给当前可见的界面（没有界面就只写日志）。 */
        @Volatile
        var listener: ((String) -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, AgentService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, AgentService::class.java).setAction(ACTION_STOP))
        }

        fun emit(text: String) {
            lastStatus = text
            Log.i(TAG, text)
            listener?.invoke(text)
        }
    }

    private lateinit var appConfig: AppConfig
    private lateinit var rootShell: RootShell

    private var workerThread: Thread? = null
    private var updateThread: Thread? = null

    @Volatile private var stopping = false
    private val busy: Boolean get() = taskActive
    @Volatile private var lastError = ""

    override fun onCreate() {
        super.onCreate()
        appConfig = AppConfig(this)
        rootShell = RootShell(cacheDir)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopping = true
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // 启动即进入前台，否则系统 5 秒内不给通知会直接杀进程
                startForeground(NOTIFICATION_ID, buildNotification("启动中…"))
                startWork()
            }
        }
        // 被杀后系统会重新拉起（intent 为 null 也走 else 分支重新开工）
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopping = true
        running = false
        workerThread?.interrupt()
        updateThread?.interrupt()
        workerThread = null
        updateThread = null
        emit("服务已停止")
        super.onDestroy()
    }

    private fun startWork() {
        if (running) return
        running = true
        stopping = false
        emit("无人值守已启动：${appConfig.baseUrl}（${appConfig.deviceId}）")

        // 1) 脚本自动更新：启动先来一次，之后每 30 分钟
        updateThread = Thread {
            if (!pauseWorker(3_000)) return@Thread
            while (!stopping) {
                if (!busy) {
                    runCatching { syncScript() }.onFailure { emit("脚本同步失败：${it.message}") }
                }
                if (!pauseWorker(UPDATE_INTERVAL_MS)) break
            }
        }.apply { isDaemon = true; start() }

        // 2) 心跳 + 领单
        workerThread = Thread {
            var failures = 0
            var retry: Pair<DispatcherClient, DispatcherClient.Claim>? = null
            while (!stopping) {
                val client = try {
                    clientFor(appConfig)
                } catch (e: Exception) {
                    emit("调度器配置无效：${e.message}")
                    updateNotification("配置无效，等待修复")
                    if (!pauseWorker(30_000)) break
                    continue
                }
                claimLock.lock()
                try {
                    if (stopping) break
                    if (retry?.first?.scope != client.scope) retry = null
                    val finalizer = ClaimFinalizer(noBackupFilesDir, client)
                    if (finalizer.recover() != null) retry = null
                    val pending = finalizer.pending()
                    if (pending != null) retry = null
                    val installingSoftware = SoftwareInstall.pending(this)
                    val ready = !installingSoftware && pending == null && canClaim()
                    val shouldClaim = try {
                        val stage = if (installingSoftware) "updating" else if (pending != null) "cleanup_pending" else if (ready) "idle" else "no_script"
                        val (active, _) = client.heartbeat(stage = stage, ready = ready)
                        ready && active != null
                    } catch (e: DispatcherClient.DispatchException) {
                        if (e.httpStatus != 409 || e.message != "HTTP 409 active_task_recovery_required") throw e
                        !installingSoftware // The server still owns this session's previous claim.
                    }
                    val claim = if (installingSoftware) null else retry?.second ?: if (shouldClaim && pending == null) client.claim() else null
                    if (claim != null) {
                        taskActive = true
                        retry = client to claim
                        updateNotification("执行任务 ${claim.taskId}")
                        runClaim(client, claim)
                        retry = null
                        updateNotification("任务已收尾")
                    }
                    if (failures > 0) emit("调度连接恢复")
                    failures = 0
                    lastError = ""
                } catch (t: Throwable) {
                    failures++
                    lastError = t.message ?: t.javaClass.simpleName
                    emit("心跳失败（$failures）：$lastError")
                    updateNotification("调度或交付失败：$lastError")
                } finally {
                    retryingClaim = retry != null
                    taskActive = false
                    claimLock.unlock()
                }
                if (!pauseWorker(if (failures == 0) HEARTBEAT_INTERVAL_MS else 10_000)) break
            }
        }.apply { isDaemon = true; start() }
    }

    private fun pauseWorker(millis: Long): Boolean = try {
        Thread.sleep(millis)
        !stopping
    } catch (_: InterruptedException) {
        false
    }

    // --- 脚本同步 ---------------------------------------------------------

    /**
     * 无人值守下的自动更新。不需要任何人点按钮。
     *
     * 每隔 30 分钟拉一次 latest.json；版本没变就是一次 200 的空检查，成本极低。
     * 正在执行任务时跳过，避免换掉引擎正在读的脚本。
     */
    private fun syncScript() {
        if (appConfig.scriptBaseUrl.isBlank()) return
        val keys = listOf(appConfig.gameKey) + GameScripts.installed(filesDir).map { it.key }
        for (key in keys.distinct()) {
            if (busy || stopping) return
            runCatching { syncGame(key) }.onFailure { emit("脚本 $key 同步失败：${it.message}") }
        }
    }

    private fun canClaim(): Boolean = GameScripts.canClaim(filesDir, appConfig.gameKey)

    private fun syncGame(key: String) {
        val client = UpdateClient(
            baseUrl = appConfig.scriptBaseUrl,
            gameKey = key,
            appVersionCode = packageVersionCode(),
            store = ScriptStore(filesDir, key),
            log = { Log.i(TAG, it) },
        )
        val result = client.checkAndApply(busy = busy)
        val text = when (result.outcome) {
            UpdateClient.Outcome.UPDATED -> "脚本已自动更新到 ${result.version}"
            UpdateClient.Outcome.UP_TO_DATE -> null
            UpdateClient.Outcome.SKIPPED_BUSY -> null
            UpdateClient.Outcome.FAILED -> "脚本更新失败〔${result.errorCode}〕${result.message}"
        }
        if (text != null) emit("[$key] $text")
        if (result.outcome == UpdateClient.Outcome.UPDATED) updateNotification("脚本 ${result.version} 已就绪")
        if (result.models.isNotEmpty()) {
            // 如实标注"下载了但没用上"：当前 APK 没有本地 ONNX 推理，
            // 说成"已就绪"会让人以为模型在跑。
            emit("[$key] 模型已同步 ${result.models.size} 个（当前版本不做本地推理，暂不使用）")
        }
    }

    // --- 采集（当前是单图最小闭环） ---------------------------------------

    /**
     * 领到任务后的完整执行：选脚本 → 跑引擎 → 收集截图 → 上报。
     *
     * 引擎（[CaptureEngine]）负责所有游戏内操作；这里只管调度和传输。
     */
    private fun runClaim(client: DispatcherClient, claim: DispatcherClient.Claim) {
        val owner = client.journalId(claim.taskId, claim.runToken)
        val dir = File(noBackupFilesDir, "pending-captures/$owner")
        val decisions = CaptureProgramStore(noBackupFilesDir).pin(dir, ::emit)
        val delivery = ClaimDelivery(dir, claim, decisions)
        check(delivery.photos.isDirectory || delivery.photos.mkdirs()) { "无法创建任务图片目录" }
        val cancel = ClaimCancellation(claim.taskId, claim.cancelRequested)
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        var stage = "launching"
        val heartbeatLock = Any()
        emit("本单采集引擎 ${decisions.version}")
        fun heartbeat(nextStage: String? = null): Boolean = synchronized(heartbeatLock) {
            if (!active.get()) return@synchronized false
            if (nextStage != null) stage = nextStage
            try {
                cancel.observe(client.heartbeat(stage = stage, ready = false, taskId = claim.taskId))
                true
            } catch (e: Exception) {
                emit("任务心跳暂时失败：${e.javaClass.simpleName}")
                false
            }
        }
        val watcher = Thread {
            try {
                while (active.get()) {
                    Thread.sleep(HEARTBEAT_INTERVAL_MS)
                    if (active.get()) heartbeat()
                }
            } catch (_: InterruptedException) {
                // This claim has finished.
            }
        }.apply { name = "capture-heartbeat"; isDaemon = true; start() }
        try {
            if (!delivery.prepared()) {
                heartbeat()
                val outcome = when {
                    cancel.cancelled -> "failed" to "cancel_requested"
                    stopping -> "failed" to "service_stopped"
                    !delivery.started.createNewFile() -> "failed" to "capture_interrupted"
                    else -> try {
                        val result = captureClaim(client, claim, delivery, ::heartbeat) { stopping || cancel.cancelled }
                        result.status to result.reason
                    } catch (e: Exception) {
                        emit("任务中断：${e.javaClass.simpleName} ${e.message.orEmpty().take(160)}")
                        "failed" to "capture_exception:${e.javaClass.simpleName}"
                    }
                }
                heartbeat("processing")
                val reason = when {
                    cancel.cancelled -> "cancel_requested"
                    stopping -> "service_stopped"
                    else -> outcome.second
                }
                delivery.prepare(outcome.first, reason, ::emit)
            }
            synchronized(heartbeatLock) { stage = "uploading" }
            val receipt = delivery.deliver(client, ClaimFinalizer(noBackupFilesDir, client), ::emit)
            val count = receipt.optJSONArray("images")?.length() ?: 0
            emit("任务 ${claim.taskId} 服务端已确认 ${receipt.optString("status")}，交付 $count 张图")
        } finally {
            active.set(false)
            watcher.interrupt()
        }
    }

    private fun captureClaim(
        client: DispatcherClient,
        claim: DispatcherClient.Claim,
        delivery: ClaimDelivery,
        reportStage: (String) -> Boolean,
        cancelled: () -> Boolean,
    ): CaptureEngine.Result {
        // 1) 选脚本：任务指定 > 界面选择 > 默认
        val key = GameScripts.resolve(filesDir, claim.gameId, claim.config.optString("game_key"))
        val library = ScriptLibrary(this, key)
        val (selection, loaded) = library.selectAndLoad(claim.config, claim.gameId)
        emit("脚本选择：$key / ${selection.name}（${selection.source}）")
        val script = loaded.script
        if(loaded.pythonSource!=null) require(packageManager.checkSignatures(packageName,"com.vmharvest.pythonruntime")==
            android.content.pm.PackageManager.SIGNATURE_MATCH) { "请先安装同签名的 Python 运行时 APK" }

        // 2) 跑引擎
        // 输入通道按脚本 input.mode 选：shell / uinput / sendevent / auto，
        // 运行期失败会自动降级到 shell。日志里会打出实际生效的通道名。
        val inputs = InputChannels(rootShell) { emit("  $it") }
        val channel = DeviceChannel(
            root = rootShell,
            referenceWidth = script.game.width,
            referenceHeight = script.game.height,
            inputChannels = inputs,
            log = { emit("  $it") },
        )
        val codes = LoginCodeChannel(claim, client,
            { com.vmharvest.agent.engine.checkCaptureActive(cancelled) },
            { com.vmharvest.agent.engine.waitForCapture(it, cancelled) })
        val fieldsSnapshot = com.vmharvest.agent.engine.TaskFields.from(claim.config, loaded.json, codes::current)
        val review = if (appConfig.classifyBusinessScreenshots) CaptureImageReview.open(this, ::emit) else null
        return try {
        review.use {
            // 视觉检测：和 OCR 同一套解析（推送优先、本地兜底）。
            // 没开就是 null → 视觉步骤如实报 vision_not_configured。
            val visionSettings = VisionSettings.resolve(loaded.json, appConfig)
            emit("视觉检测：${visionSettings.describe()}")
            val vision = if (visionSettings.enabled) {
                VisionClient(visionSettings) { emit("  $it") }
            } else null
            val recognizer = OcrEngine.resolve(this, loaded.json, appConfig)
            val fields = ResultOcr(loaded.json.optJSONArray("result_ocr"), recognizer)
            CaptureEngine(
                decisions = delivery.decisions,
                reviewFailure = if(appConfig.localAiOnFailure) { session ->
                    val analysis=LocalModel(this,cancelled).use { it.analyze(session.screencap(),
                        "描述阻碍采集的提示或弹窗，列出可见按钮。不要执行或建议账号、交易、支付操作。") }
                    File(delivery.photos,"local-analysis.json").writeText(org.json.JSONObject().put("analysis",analysis).toString())
                    emit("本地异常分析已保存")
                } else null,
                recordProperty = { rule,value -> delivery.recordField(rule,value,File(delivery.photos,".live-property")) },
                script = script,
                taskFields = fieldsSnapshot,
                awaitCode = codes::await,
                python = loaded.pythonSource?.let { source -> { session ->
                    PythonCollector(this, source, selection.name, claim.captureOptions, session,
                        delivery.photos, { name, category, step, group ->
                            delivery.record(name, category, step, group); fields.onImage(name, delivery)
                        }, { emit("  $it") }, delivery.decisions).run()
                } },
                channel = channel,
                root = rootShell,
                ocr = recognizer,
                outputDir = delivery.photos,
                log = { emit("  $it") },
                shouldStop = cancelled,
                reportStage = reportStage,
                businessMenu = { hints ->
                    BusinessMenu.execute(this, rootShell, script.game.packageName, hints, claim.config, claim.captureOptions, cancelled)
                },
                onShot = { name, category, step, group ->
                    delivery.record(name, category, step, group)
                    fields.onImage(name, delivery)
                    if (review != null && delivery.isSelectedImage(name)) review.offer(File(delivery.photos, name))
                },
                vision = vision,
            ).run(selection.name).also { result ->
                if (result.status != "success" && !cancelled() && script.game.packageName.isNotBlank() &&
                    rootShell.foregroundPackage() == script.game.packageName) {
                    runCatching { delivery.rememberFailure { rootShell.screenshot() } }
                        .onFailure { emit("无法取得失败现场：${it.javaClass.simpleName}") }
                }
            }
        }
        } finally {
            codes.close()
            runCatching { channel.close() }
                .onFailure { emit("释放输入通道失败：${it.javaClass.simpleName}") }
        }
    }

    private fun waitForForeground(packageName: String, timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline && !stopping) {
            last = rootShell.foregroundPackage()
            if (last == packageName) return last
            Thread.sleep(800)
        }
        return last
    }

    /**
     * 等画面能截：只判断"窗口有内容、画面稳定"，**不判断是什么界面**。
     *
     * 这里刻意不做任何游戏内动作——不点启动按钮、不选角、不关弹窗。
     * 那些属于采集引擎的职责（引擎拿到任务后自己按脚本推进）。
     *
     * app 能做的判断只有两类，都是与业务无关的：
     * 1. 截图够不够大（排除加载条/黑屏）
     * 2. 连续两帧大小接近（排除过渡动画）
     *
     * @return null 表示可以截；否则返回失败原因。
     */
    private fun waitForRenderableScreen(timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastSize = 0
        var stable = 0
        while (System.currentTimeMillis() < deadline && !stopping) {
            val fg = rootShell.foregroundPackage()
            if (fg != appConfig.gamePackage && fg.isNotBlank()) {
                return "left_game:$fg"
            }
            val png = runCatching { rootShell.screenshot() }.getOrNull()
            if (png == null) {
                Thread.sleep(1_500)
                continue
            }
            if (png.size < MIN_SHOT_BYTES) {
                stable = 0
                lastSize = png.size
                Thread.sleep(1_500)
                continue
            }
            stable = if (lastSize > 0 && png.size.coerceAtMost(lastSize) * 10 >= lastSize * 8) stable + 1 else 0
            lastSize = png.size
            if (stable >= 1) return null
            Thread.sleep(1_500)
        }
        return "screen_not_renderable"
    }

    private fun inspectShot(png: ByteArray): String? {
        if (png.size < MIN_SHOT_BYTES) return "screenshot_too_small:${png.size}"
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size, options)
            ?: return "screenshot_undecodable"
        try {
            var sum = 0L
            var count = 0
            val stepX = (bmp.width / 12).coerceAtLeast(1)
            val stepY = (bmp.height / 12).coerceAtLeast(1)
            val px = IntArray(1)
            for (y in 0 until bmp.height step stepY) {
                for (x in 0 until bmp.width step stepX) {
                    bmp.getPixels(px, 0, 1, x, y, 1, 1)
                    val c = px[0]
                    sum += ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
                    count++
                }
            }
            if (count > 0 && sum / count < MIN_BRIGHTNESS) return "screenshot_too_dark:mean=${sum / count}"
            return null
        } finally {
            bmp.recycle()
        }
    }

    private fun packageVersionCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else @Suppress("DEPRECATION") it.versionCode
        }
    } catch (t: Throwable) {
        0
    }

    // --- 通知 -------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "采集代理", NotificationManager.IMPORTANCE_LOW).apply {
                description = "vmharvest 无人值守运行状态"
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("vmharvest 无人值守")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        }
    }


}
