package com.vmharvest.agent

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.ScrollingMovementMethod
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject

/**
 * 遥控器 + 显示屏。
 *
 * 真正的活在 [AgentService] 里跑——界面死掉、被切走都不影响采集。
 * 所以这里只做三件事：配置、启停服务、把服务日志显示出来。
 *
 * 布局：
 * ```
 * 标题 + 三个状态徽标（服务 / 脚本 / OCR）
 * 运行控制卡片（启动 · 停止 · 同步 · 显示脚本 · 对比）
 * 连接配置卡片（默认收起）
 * 脚本选择卡片
 * 运行日志卡片（占满剩余高度，自己滚动）
 * ```
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_NOTIFICATION = 1001
        private const val REQ_CLASSIFIER = 1002
        private const val MAX_LOG_CHARS = 20_000
    }

    private lateinit var appConfig: AppConfig
    private lateinit var scriptStore: ScriptStore
    private lateinit var scriptLibrary: ScriptLibrary

    private lateinit var serviceBadge: TextView
    private lateinit var scriptBadge: TextView
    private lateinit var ocrBadge: TextView
    private lateinit var cleanupButton: MaterialButton
    private lateinit var softwareUpdate: SoftwareUpdate
    private lateinit var engineUpdate: SoftwareUpdate
    private var submittingCleanup = false
    private val refreshCleanup = Runnable { refreshCleanupButton() }

    private lateinit var baseInput: LinearLayout
    private lateinit var deviceInput: LinearLayout
    private lateinit var tokenInput: LinearLayout
    private lateinit var packageInput: LinearLayout
    private lateinit var gameKeyInput: LinearLayout
    private lateinit var scriptInput: LinearLayout
    private lateinit var softwareInput: LinearLayout
    private lateinit var ocrInput: LinearLayout
    private lateinit var visionInput: LinearLayout
    private lateinit var autoBootBox: MaterialCheckBox
    private lateinit var classifyBox: MaterialCheckBox
    private lateinit var importClassifier: MaterialButton
    private lateinit var classifierFormat: TextView
    private lateinit var configToggle: TextView
    private lateinit var configCard: Ui.Card

    private lateinit var scriptSpinner: Spinner
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var headerScroll: ScrollView

    /** 程序自己设下拉选中项时，别把它当成用户选择存进偏好。 */
    private var suppressSpinnerSave = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appConfig = AppConfig(this)
        scriptStore = ScriptStore(filesDir, appConfig.gameKey)
        scriptLibrary = ScriptLibrary(this, appConfig.gameKey)

        buildUi()
        requestNotificationPermission()
    }

    // --- 布局 -------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 上面是可滚的操作区，下面是固定的日志区，一屏看全，不用切页。
        headerScroll = ScrollView(this).apply { isFillViewport = false }
        headerScroll.addView(buildMainPage())
        root.addView(headerScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(buildLogCard(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            marginStart = Ui.dp(this@MainActivity, 12)
            marginEnd = Ui.dp(this@MainActivity, 12)
            topMargin = Ui.dp(this@MainActivity, 6)
            bottomMargin = Ui.dp(this@MainActivity, 10)
        })

        setContentView(root)
    }

    /** 主页面：状态 + 运行控制 + 连接配置 + 脚本。整页可滚。 */
    private fun buildMainPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 10), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 12))
        }

        page.addView(TextView(this).apply {
            text = "vmharvest agent"
            textSize = 20f
            setTextColor(Ui.onSurface(this@MainActivity))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(Ui.dp(this@MainActivity, 2), 0, 0, Ui.dp(this@MainActivity, 8))
        })

        serviceBadge = Ui.badge(this, "● 未知", Ui.onSurfaceVariant(this))
        scriptBadge = Ui.badge(this, "脚本 —", Ui.onSurfaceVariant(this))
        ocrBadge = Ui.badge(this, "OCR —", Ui.onSurfaceVariant(this))
        page.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(serviceBadge)
            addView(scriptBadge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = Ui.dp(this@MainActivity, 8) })
            addView(ocrBadge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = Ui.dp(this@MainActivity, 8) })
        })

        // 运行控制
        page.addView(Ui.spacer(this))
        val controls = Ui.card(this)
        controls.add(Ui.sectionTitle(this, "运行控制"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = Ui.dp(this@MainActivity, 10) })
        controls.add(Ui.buttonRow(
            this,
            Ui.filledButton(this, "启动") { startAgent() },
            Ui.dangerButton(this, "停止") { stopAgent() },
            Ui.outlinedButton(this, "同步脚本") { syncNow() },
        ))
        controls.add(Ui.spacer(this, 6))
        controls.add(Ui.buttonRow(
            this,
            Ui.textButton(this, "显示脚本") { showScript() },
            Ui.textButton(this, "对比 OCR") { compareOcr() },
        ))
        cleanupButton = Ui.outlinedButton(this, "确认上单账号已清理") { reviewCleanup() }
        cleanupButton.visibility = View.GONE
        controls.add(cleanupButton)
        val update = Ui.outlinedButton(this, "检查软件更新") { softwareUpdate.click() }
        softwareUpdate = SoftwareUpdate(this, update)
        val engineButton = Ui.outlinedButton(this, "检查采集引擎更新") { engineUpdate.click() }
        engineUpdate = SoftwareUpdate(this, engineButton, UpdateComponent.CAPTURE_ENGINE)
        controls.add(Ui.buttonRow(this, update, engineButton))
        controls.add(Ui.textButton(this, "本地运行组件") { LocalComponents.show(this) })
        Ui.addCard(page, controls)

        // 连接配置
        page.addView(Ui.spacer(this))
        Ui.addCard(page, buildConfigCard())

        // 脚本选择
        page.addView(Ui.spacer(this))
        val scriptCard = Ui.card(this)
        scriptCard.add(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.sectionTitle(this@MainActivity, "脚本"), LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "任务指定时以任务为准"
                textSize = 10f
                setTextColor(Ui.onSurfaceVariant(this@MainActivity))
            })
        })
        scriptSpinner = Spinner(this, Spinner.MODE_DROPDOWN).apply {
            setPadding(Ui.dp(this@MainActivity, 4), Ui.dp(this@MainActivity, 6),
                Ui.dp(this@MainActivity, 4), Ui.dp(this@MainActivity, 6))
        }
        scriptCard.add(scriptSpinner, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this@MainActivity, 48)))
        Ui.addCard(page, scriptCard)

        return ScrollView(this).apply {
            isFillViewport = false
            addView(page)
        }
    }

    /** 日志卡片：固定在页面下半截，自己滚动，不跟着上面一起滚。 */
    private fun buildLogCard(): View {
        val (card, column) = Ui.cardWrapped(this)

        column.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.sectionTitle(this@MainActivity, "运行日志"), LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.textButton(this@MainActivity, "清屏") {
                LogBuffer.clear()
                render()
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })

        logScroll = ScrollView(this).apply { isFillViewport = true }
        logView = TextView(this).apply {
            textSize = 11f
            setTextColor(Ui.onSurface(this@MainActivity))
            setLineSpacing(Ui.dp(this@MainActivity, 3).toFloat(), 1f)
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            movementMethod = ScrollingMovementMethod()
            setPadding(Ui.dp(this@MainActivity, 2), 0, Ui.dp(this@MainActivity, 2), 0)
        }
        logScroll.addView(logView)
        column.addView(logScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return card
    }

    private fun buildConfigCard(): Ui.Card {
        configCard = Ui.card(this)
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        configToggle = TextView(this).apply {
            text = "连接配置（展开）"
            textSize = 11f
            setTextColor(Ui.primary(this@MainActivity))
            letterSpacing = 0.1f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            isClickable = true
            setPadding(0, Ui.dp(this@MainActivity, 6), 0, Ui.dp(this@MainActivity, 6))
            setOnClickListener { toggleConfig() }
        }
        toggleRow.addView(configToggle, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toggleRow.addView(Ui.textButton(this, "保存") { saveConfig() })
        configCard.add(toggleRow)

        baseInput = Ui.inputField(this, "调度器地址", appConfig.baseUrl, "…/internal/mobile")
        deviceInput = Ui.inputField(this, "设备编号", appConfig.deviceId)
        tokenInput = Ui.inputField(this, "设备令牌", appConfig.deviceToken)
        packageInput = Ui.inputField(this, "游戏包名", appConfig.gamePackage)
        gameKeyInput = Ui.inputField(this, "游戏脚本标识", appConfig.gameKey, "Studio 发布时的游戏标识")
        scriptInput = Ui.inputField(this, "脚本发布地址", appConfig.scriptBaseUrl, "自动补 /releases")
        softwareInput = Ui.inputField(this, "软件版本服务", appConfig.softwareBaseUrl, "默认使用 19011 端口")
        ocrInput = Ui.inputField(this, "OCR 服务地址", appConfig.ocrUrl, "判断主界面 / 关弹窗靠它")
        visionInput = Ui.inputField(this, "视觉检测地址", appConfig.visionUrl, "图像模型的 /detect 服务，留空则不启用")
        autoBootBox = MaterialCheckBox(this).apply {
            text = "开机自动启动（无人值守）"
            textSize = 12f
            isChecked = appConfig.autoStartOnBoot
        }

        listOf(baseInput, deviceInput, tokenInput, gameKeyInput, packageInput, scriptInput, softwareInput, ocrInput, visionInput, autoBootBox)
            .forEach { configCard.add(it) }
        classifyBox = MaterialCheckBox(this).apply {
            text = "本地分类已采业务截图"
            isChecked = appConfig.classifyBusinessScreenshots
            setOnCheckedChangeListener { _, enabled -> appConfig.classifyBusinessScreenshots = enabled }
        }
        importClassifier = Ui.textButton(this, "选择或替换截图分类模型（ONNX）") {
            val choose = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(choose, REQ_CLASSIFIER)
        }
        configCard.add(classifyBox)
        configCard.add(importClassifier)
        classifierFormat = TextView(this).apply {
            text = "单文件 ONNX，最大 64 MiB。输入 float32 RGB [1,3,224,224]，像素除以 255，等比缩放后居中补黑。输出 [1,3]，依次为背包、角色、其他的概率。"
            textSize = 12f
        }
        configCard.add(classifierFormat)
        classifyBox.isEnabled = ScreenshotClassifier.get(this).installed
        toggleConfig(expand = false)
        return configCard
    }

    @Deprecated("Activity uses the platform document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if(requestCode==LocalComponents.IMPORT_MODEL && resultCode==RESULT_OK) {
            data?.data?.let { LocalComponents.import(this,it,::append) };return
        }
        if (requestCode != REQ_CLASSIFIER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val models = ScreenshotClassifier.get(this)
        importClassifier.isEnabled = false
        Thread {
            val result = runCatching {
                requireNotNull(contentResolver.openInputStream(uri)) { "无法读取所选文件" }.use(models::install)
            }
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    importClassifier.isEnabled = true
                    classifyBox.isEnabled = models.installed
                    append(result.fold({ "截图分类模型已就绪。启用后从下一单开始使用。" },
                        { "导入失败：${it.message ?: it.javaClass.simpleName}" }))
                }
            }
        }.start()
    }

    private fun toggleConfig(expand: Boolean? = null) {
        val show = expand ?: (baseInput.visibility != View.VISIBLE)
        val visibility = if (show) View.VISIBLE else View.GONE
        listOf<View>(baseInput, deviceInput, tokenInput, gameKeyInput, packageInput, scriptInput, softwareInput, ocrInput, visionInput, autoBootBox,
            classifyBox, importClassifier, classifierFormat)
            .forEach { it.visibility = visibility }
        configToggle.text = if (show) "连接配置（收起）" else "连接配置（展开）"
    }

    // --- 生命周期 ---------------------------------------------------------

    override fun onResume() {
        super.onResume()
        softwareUpdate.resumed()
        engineUpdate.resumed()
        AgentService.listener = { line -> runOnUiThread {
            append(line)
            cleanupButton.removeCallbacks(refreshCleanup)
            cleanupButton.postDelayed(refreshCleanup, 200)
        } }
        render()
        refreshServiceState()
        runCatching { refreshScripts() }
        if (appConfig.autoStartOnBoot && !AgentService.running) {
            runCatching { startAgent(silent = true) }
        }
    }

    override fun onPause() {
        softwareUpdate.paused()
        AgentService.listener = null
        cleanupButton.removeCallbacks(refreshCleanup)
        super.onPause()
    }

    // --- 日志 -------------------------------------------------------------

    private fun append(line: String) {
        LogBuffer.append(line)
        if (isFinishing || isDestroyed) return
        runOnUiThread { render(scrollToEnd = true) }
    }

    /**
     * 渲染日志。按行着色：错误红、警告黄、成功绿，其余常规色——
     * 出问题时不用一行行读，颜色先跳出来。
     */
    private fun render(scrollToEnd: Boolean = false) {
        if (!::logView.isInitialized) return
        val text = LogBuffer.text()
        if (text.isEmpty()) {
            logView.text = "（暂无日志）"
            logView.setTextColor(Ui.onSurfaceVariant(this))
            return
        }
        val spanned = SpannableStringBuilder(text)
        var start = 0
        for (line in text.lineSequence()) {
            val end = start + line.length
            if (line.isNotBlank()) {
                spanned.setSpan(
                    ForegroundColorSpan(logColor(line)),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            start = end + 1
        }
        logView.text = spanned
        if (scrollToEnd) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /**
     * 日志着色。只用**行首标记**决定颜色，不做关键词匹配。
     *
     * 关键词匹配踩过坑：「数据来源：…失败规则=failure.json」因为含「失败」
     * 两个字被整行染红，看着像出错了。所以约定：
     * - `✗` 红（明确的失败）
     * - `!` 黄（警告/跳过）
     * - `✓` 绿（成功）
     * - `›` / `  ·` 灰（次要信息）
     * - 其余常规色
     */
    private fun logColor(line: String): Int = when {
        line.startsWith("✗") -> Ui.error(this)
        line.startsWith("!") -> 0xFFD29922.toInt()
        line.startsWith("✓") -> 0xFF3FB950.toInt()
        line.startsWith("›") || line.startsWith("  ·") -> Ui.onSurfaceVariant(this)
        else -> Ui.onSurface(this)
    }

    private fun refreshServiceState() {
        refreshCleanupButton()
        val running = AgentService.running
        paintBadge(serviceBadge, if (running) "● 运行中" else "● 已停止",
            if (running) 0xFF3FB950.toInt() else Ui.error(this))

        val version = scriptStore.currentVersion().ifBlank { "" }
        paintBadge(
            scriptBadge,
            if (version.isBlank()) "${scriptStore.gameKey} 未下载" else "${scriptStore.gameKey} · $version",
            if (version.isBlank()) 0xFFD29922.toInt() else Ui.primary(this),
        )

        val ocr = scriptStore.currentJson()?.let { OcrSettings.resolve(it, appConfig) }
            ?: OcrSettings.resolve(null, appConfig)
        paintBadge(ocrBadge, "OCR ${ocr.mode.wire}", Ui.onSurfaceVariant(this))
    }

    internal data class CleanupSelection(
        val taskId: String, val deviceId: String, val endpoint: String, val session: String,
    ) {
        fun submit(current: CleanupSelection?, send: (String) -> Unit): String {
            if (this != current) return "设备或待清理任务已变更，请核对当前任务后重新确认。"
            return try {
                send(taskId)
                "✓ 调度器已确认上单账号清理完成"
            } catch (_: Exception) {
                "✗ 未收到调度器的清理确认，请核对连接后重试"
            }
        }
    }

    private fun cleanupSelection(): CleanupSelection? {
        val task = runCatching { AgentService.pendingCleanup(applicationContext) }.getOrNull() ?: return null
        return CleanupSelection(task, appConfig.deviceId, appConfig.baseUrl, appConfig.sessionId)
    }

    private fun refreshCleanupButton() {
        cleanupButton.visibility = if (cleanupSelection() == null) View.GONE else View.VISIBLE
        cleanupButton.isEnabled = !submittingCleanup
        cleanupButton.text = if (submittingCleanup) "正在提交清理确认…" else "确认上单账号已清理"
    }

    private fun reviewCleanup() {
        val selected = cleanupSelection() ?: run { refreshCleanupButton(); return }
        MaterialAlertDialogBuilder(this)
            .setTitle("确认上单账号已清理？")
            .setMessage("设备 ${selected.deviceId}，任务 ${selected.taskId}。\n\n" +
                "请先亲自退出上一单使用的游戏账号，并清除该账号在此设备上保存的登录凭据。" +
                "两项均已完成后再提交，调度器将据此允许设备继续接单。")
            .setNegativeButton("取消", null)
            .setPositiveButton("我已完成，提交确认") { _, _ -> submitCleanup(selected) }
            .show()
    }

    private fun submitCleanup(selected: CleanupSelection) {
        if (submittingCleanup) return
        submittingCleanup = true
        refreshCleanupButton()
        Thread {
            val message = selected.submit(cleanupSelection()) { expected ->
                val scope = DispatcherClient.scopeOf(selected.endpoint, selected.deviceId, selected.session)
                AgentService.confirmCleanup(applicationContext, expected, scope)
            }
            runOnUiThread {
                submittingCleanup = false
                if (!isFinishing && !isDestroyed) {
                    append(message)
                    refreshCleanupButton()
                }
            }
        }.start()
    }

    private fun paintBadge(badge: TextView, text: String, tint: Int) {
        badge.text = text
        badge.setTextColor(tint)
        val drawable = badge.background as com.google.android.material.shape.MaterialShapeDrawable
        drawable.fillColor = android.content.res.ColorStateList.valueOf(Ui.withAlpha(tint, 0.14f))
        drawable.strokeColor = android.content.res.ColorStateList.valueOf(Ui.withAlpha(tint, 0.45f))
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
            }
        }
    }

    // --- 动作 -------------------------------------------------------------

    private fun saveConfig() {
        val key = Ui.textOf(gameKeyInput).trim()
        if (!GameScripts.validKey(key)) {
            append("游戏标识须为 2 至 32 个小写字母、数字、下划线或连字符")
            return
        }
        appConfig.baseUrl = Ui.textOf(baseInput)
        appConfig.deviceId = Ui.textOf(deviceInput)
        appConfig.deviceToken = Ui.textOf(tokenInput)
        appConfig.gamePackage = Ui.textOf(packageInput)
        appConfig.gameKey = key
        appConfig.scriptBaseUrl = Ui.textOf(scriptInput)
        appConfig.softwareBaseUrl = Ui.textOf(softwareInput)
        softwareUpdate.resumed()
        engineUpdate.resumed()
        appConfig.ocrUrl = Ui.textOf(ocrInput)
        // 视觉地址留空 = 本地兜底值也不会被用上（VisionSettings 只在推送里带地址时启用）
        appConfig.visionUrl = Ui.textOf(visionInput).ifBlank { AppConfig.DEFAULT_VISION_URL }
        appConfig.autoStartOnBoot = autoBootBox.isChecked
        scriptStore = ScriptStore(filesDir, key)
        scriptLibrary = ScriptLibrary(this, key)
        append("✓ 配置已保存")
        refreshServiceState()
        refreshScripts()
    }

    private fun startAgent(silent: Boolean = false) {
        if (appConfig.deviceToken.length < 16) {
            append("✗ 设备令牌未设置，先填配置再启动")
            toggleConfig(expand = true)
            return
        }
        AgentService.start(this)
        if (!silent) append("› 已请求启动无人值守服务")
        serviceBadge.postDelayed({ refreshServiceState() }, 800)
    }

    private fun stopAgent() {
        AgentService.stop(this)
        append("› 已停止")
        serviceBadge.postDelayed({ refreshServiceState() }, 500)
    }

    private fun syncNow() {
        val target = scriptStore
        val url = appConfig.scriptBaseUrl
        Thread {
            val client = UpdateClient(
                baseUrl = url,
                gameKey = target.gameKey,
                appVersionCode = packageVersionCode(),
                store = target,
                log = { runOnUiThread { append("[同步] $it") } },
            )
            val r = runCatching { client.checkAndApply(busy = AgentService.taskActive) }
                .getOrElse {
                    runOnUiThread { append("[同步] ✗ ${it.message}"); refreshServiceState() }
                    return@Thread
                }
            runOnUiThread {
                append(
                    when (r.outcome) {
                        UpdateClient.Outcome.UPDATED -> "[同步] ✓ 脚本已更新到 ${r.version}"
                        UpdateClient.Outcome.UP_TO_DATE -> "[同步] 已是最新（${r.version}）"
                        UpdateClient.Outcome.SKIPPED_BUSY -> "[同步] 任务执行中，稍后再试"
                        UpdateClient.Outcome.FAILED -> "[同步] ✗ ${r.errorCode} ${r.message}"
                    },
                )
                refreshServiceState()
                refreshScripts()
            }
        }.start()
    }

    /**
     * 把本地脚本**真正解析一遍**并逐条列出读到了什么。
     *
     * 弹窗规则以前会被静默丢掉（`{"match":{...},"press":"esc"}` 解析失败后被吞），
     * 只看文件在不在根本发现不了，所以必须把解析结果打出来。
     */
    private fun showScript() {
        val json: JSONObject = scriptStore.currentJson() ?: run {
            append("✗ 本地还没有脚本（版本：${scriptStore.currentVersion().ifBlank { "无" }}）")
            return
        }
        val game = json.optJSONObject("game") ?: run {
            append("✗ 脚本缺少 game 段")
            return
        }
        val blocks = json.optJSONObject("blocks")?.length() ?: 0
        val keys = json.optJSONObject("keymap")?.length() ?: 0
        val flows = json.optJSONObject("flows")?.keys()?.asSequence()?.joinToString("/") ?: "无"
        append("版本 ${scriptStore.currentVersion()} · ${game.optString("key")} ${game.optString("name")}")
        append("› 积木 $blocks 个 · 键位 $keys 项 · 流程 $flows")

        val parsed = runCatching { scriptStore.loadScript() }.getOrElse {
            append("✗ 脚本解析失败：${it.javaClass.simpleName}: ${it.message}")
            return
        } ?: run {
            append("✗ 本地没有 flow.json")
            return
        }
        append("› 数据来源：${parsed.sources.describe()}")

        val dismiss = parsed.dismiss
        if (dismiss.isEmpty()) {
            append("! 弹窗规则：无")
        } else {
            append("✓ 弹窗规则 ${dismiss.size} 条：")
            dismiss.forEach { append("  · ${it.label()}") }
        }

        val rules = parsed.failureRules
        if (rules.isEmpty()) {
            append("! 失败兜底：无")
        } else {
            append("✓ 失败兜底 ${rules.size} 条（按顺序，第一条命中即执行）：")
            rules.forEach { append("  · ${it.label()}") }
        }

        val launch = parsed.launch
        if (launch == null) {
            append("! 启动配置：无 launch.json（走默认）")
        } else {
            append("✓ 启动配置：")
            append("  · 入口 ${launch.slots.ifEmpty { listOf("（空）") }.joinToString(" / ")}")
            append("  · 点启动按钮=${launch.clickLauncher} · 点后核对=${launch.checkAfterClick}")
            append("  · 等待超时=${launch.launchTimeoutSeconds.toInt()}s · click_mode=${launch.clickMode}")
        }
    }

    /**
     * 同一张截图分别走远程和内置，比较识别结果。
     * 这是验收内置 OCR 是否可用的唯一办法——只看日志说"成功"没有意义。
     */
    private fun compareOcr() {
        Thread {
            val png = runCatching { RootShell(cacheDir).screenshot() }.getOrElse {
                runOnUiThread { append("✗ 截图失败：${it.message}") }
                return@Thread
            }
            runOnUiThread { append("› 对比中，截图 ${png.size / 1024} KB…") }

            val remote = runCatching {
                OcrClient(appConfig.ocrUrl, appConfig.ocrTimeoutMs, 0f).recognize(png)
            }.onFailure {
                runOnUiThread { append("! 远程异常：${it.javaClass.simpleName}: ${it.message}") }
            }.getOrDefault(emptyList())
            val embedded = runCatching {
                EmbeddedOcr.get(this).recognize(png)
            }.onFailure {
                runOnUiThread { append("! 内置异常：${it.javaClass.simpleName}: ${it.message}") }
            }.getOrDefault(emptyList())

            val remoteText = remote.map { it.text }.filter { it.isNotBlank() }
            val embeddedText = embedded.map { it.text }.filter { it.isNotBlank() }
            val rSet = remoteText.toSet()
            val eSet = embeddedText.toSet()
            val same = rSet.intersect(eSet)
            val onlyRemote = rSet - eSet
            val onlyEmbedded = eSet - rSet

            runOnUiThread {
                append("—— OCR 对比 ——")
                append("› 远程：${remoteText.size} 块 · 内置：${embeddedText.size} 块")
                val rate = if (rSet.isEmpty()) 0.0 else same.size * 100.0 / rSet.size
                append("✓ 完全一致：${same.size} 块（召回率 ${"%.1f".format(rate)}%，以远程为基准）")
                if (onlyRemote.isNotEmpty()) append("! 仅远程有：${onlyRemote.take(8).joinToString(" | ")}")
                if (onlyEmbedded.isNotEmpty()) append("› 仅内置有：${onlyEmbedded.take(8).joinToString(" | ")}")
            }
        }.start()
    }

    /**
     * 刷新脚本下拉列表，并恢复上次的选择。
     *
     * 两个坑：
     * 1. `setSelection` 会回调一次 `onItemSelected`，必须用 [suppressSpinnerSave]
     *    挡住——否则程序自己设的默认项会被当成"用户选择"存进偏好，
     *    下次任务就按它跑（曾经把 studio 的登录草稿流程 `flow` 存了进去）。
     * 2. 恢复选择时只认真正存在的流程；存进去的偏好如果已经不在脚本里，
     *    退回 [Script.defaultFlowName]（只认 `full`）。
     */
    private fun refreshScripts() {
        val displayedLibrary = scriptLibrary
        val names = displayedLibrary.available()
        val items = if (names.isEmpty()) listOf("（暂无脚本）") else names

        suppressSpinnerSave = true
        scriptSpinner.onItemSelectedListener = null
        scriptSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

        val saved = scriptLibrary.preferred
        val preferred = if (saved.isNotBlank() && items.contains(saved)) {
            saved
        } else {
            scriptLibrary.load(scriptLibrary.selectFor(JSONObject())).getOrNull()
                ?.defaultFlowName().orEmpty()
        }
        val index = items.indexOf(preferred).takeIf { it >= 0 } ?: 0
        scriptSpinner.setSelection(index)
        suppressSpinnerSave = false

        scriptSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val picked = items.getOrNull(position) ?: return
                if (picked.startsWith("（")) return
                if (suppressSpinnerSave || displayedLibrary !== scriptLibrary) return
                displayedLibrary.preferred = picked
                append("› 脚本已选：$picked（已保存）")
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    }

    private fun packageVersionCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else @Suppress("DEPRECATION") it.versionCode
        }
    } catch (t: Throwable) {
        0
    }
}
