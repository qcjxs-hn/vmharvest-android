package com.vmharvest.agent.engine

/**
 * 纯 JVM 校验器：验 `android-failure-launch-spec.md` §5 里不依赖设备的那几条。
 *
 * 为什么不放 `src/test`：本机 Gradle 是离线模式，JUnit 没进缓存，
 * 加测试依赖会直接构建失败。这里不引入任何依赖，跑法见 `probe/run-spec-check.ps1`。
 */
object ScriptSpecCheck {

    private var passed = 0
    private val failures = mutableListOf<String>()

    @JvmStatic
    fun main(args: Array<String>) {
        checkDismissPressParsed()
        checkBadDismissSkipped()
        checkBareMatchStillWorks()
        checkSchema99Ignored()
        checkFailureFileWins()
        checkFlowFallbackWhenNoSidecar()
        checkAllWhenKinds()
        checkAllActionKinds()
        checkLegacyFailureShape()
        checkLaunchParsed()
        checkUnknownLaunchKeysIgnored()
        checkBlankAndFrozenVerdicts()
        checkCancellableWaits()
        // req-app-parity.md 的新语义
        checkOverridesApplied()
        checkOverridesRejectedUnknownKey()
        checkOverridesIsolatedPerFlowItem()
        checkDisabledDisablesPrevious()
        checkBranchParsed()
        checkColorParsed()
        checkColorInvalidRegionRejected()
        checkPressKeysLoaded()
        checkPressKeysAbsentKeepsOldBehaviour()
        checkShotRegions()
        // studio input.android.mode 契约
        checkAndroidInputModeRead()
        checkDesktopOnlyFallsBackToAuto()

        println("通过 $passed 项，失败 ${failures.size} 项")
        failures.forEach { println("  ✗ $it") }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("有 ${failures.size} 项未通过")
        }
    }

    private fun expect(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
        } else {
            failures.add(if (detail.isBlank()) name else "$name — $detail")
        }
    }

    private fun checkShotRegions() {
        val raw = """{"game":{"key":"sample"},"blocks":{
            "bag":{"file":"bag.png","crop":[10,20,90,80],"masks":[[1,2,3,4]]}
        },"flows":{"base":{"blocks":["bag"]},"alternate":{"blocks":[
            {"block":"bag","overrides":{"crop":[0,0,50,40],"masks":[[2,4,6,8]]}}
        ]}}}"""
        val script = Script.parse(raw)
        val base = script.stepsOf("base").single().shotRegions
        val alternate = script.stepsOf("alternate").single().shotRegions
        expect("积木截图继承裁剪和遮罩", base == ShotRegions(Rect(10,20,90,80), listOf(Rect(1,2,3,4))))
        expect("流程项可独立覆盖截图区域", alternate == ShotRegions(Rect(0,0,50,40), listOf(Rect(2,4,6,8))))
        expect("缩放遮罩时边缘完整覆盖", Rect(1,2,3,4).toPixels(4,5,9,11) == Rect(2,4,7,9))
        expect("越界遮罩拒绝交图", runCatching { Rect(0,0,9,2).toPixels(4,5,9,11) }.isFailure)
        val pixel = intArrayOf(0xff000000.toInt(), -1, 0xff000000.toInt())
        blurShotRegion(pixel, 3, 1, 1)
        expect("遮罩只使用区域内部像素", pixel.all { it == 0xff555555.toInt() })
    }

    private fun checkDismissPressParsed() {
        val script = Script.parse(
            flowText = flowJson(dismiss = """[{"match":{"by":"ocr","text":"公告"},"press":"esc"}]"""),
        )
        expect("§5 press 规则能读出来", script.dismiss.size == 1, "实际 ${script.dismiss.size} 条")
        val action = script.dismiss.firstOrNull()?.action
        expect("§5 press 动作是 Press(esc)", action is DismissAction.Press && action.key == "esc", "$action")
    }

    private fun checkBadDismissSkipped() {
        val script = Script.parse(
            flowText = flowJson(
                dismiss = """[
                    {"match":{"by":"ocr","text":"坏规则"}},
                    {"by":"ocr","text":"好规则"}
                ]""",
            ),
        )
        // 坏的跳过、好的保留，整份脚本不挂
        expect("§5 非法 dismiss 被跳过", script.dismiss.size == 1, "实际 ${script.dismiss.size} 条")
        expect(
            "§5 跳过坏规则后好规则仍在",
            script.dismiss.firstOrNull()?.match?.text == "好规则",
            "${script.dismiss.firstOrNull()?.match?.text}",
        )
    }

    private fun checkBareMatchStillWorks() {
        val script = Script.parse(
            flowText = flowJson(dismiss = """[{"by":"ocr","text":"断线重连"}]"""),
        )
        val rule = script.dismiss.firstOrNull()
        expect("§5 裸 match 仍然生效", rule != null && rule.action == null, "${rule?.action}")
    }

    private fun checkSchema99Ignored() {
        val failure = """{"schema":99,"dismiss":[{"by":"ocr","text":"不该生效"}]}"""
        val script = Script.parse(
            flowText = flowJson(dismiss = """[{"by":"ocr","text":"来自 flow"}]"""),
            failureText = failure,
        )
        expect(
            "§5 schema 99 被忽略、退回 flow.json",
            script.dismiss.firstOrNull()?.match?.text == "来自 flow",
            "${script.dismiss.firstOrNull()?.match?.text}",
        )
    }

    private fun checkFailureFileWins() {
        val script = Script.parse(
            flowText = flowJson(dismiss = """[{"by":"ocr","text":"来自 flow"}]"""),
            failureText = """{"schema":1,"dismiss":[{"by":"ocr","text":"来自 failure.json"}]}""",
        )
        expect(
            "§4.2 failure.json 优先",
            script.dismiss.firstOrNull()?.match?.text == "来自 failure.json",
            "${script.dismiss.firstOrNull()?.match?.text}",
        )
    }

    private fun checkFlowFallbackWhenNoSidecar() {
        val script = Script.parse(flowText = flowJson(dismiss = """[{"by":"ocr","text":"来自 flow"}]"""))
        expect(
            "§5 删掉 failure.json 后 flow.json 的 dismiss 仍生效",
            script.dismiss.firstOrNull()?.match?.text == "来自 flow",
            "${script.dismiss.firstOrNull()?.match?.text}",
        )
    }

    private fun checkAllWhenKinds() {
        val kinds = listOf("text", "fail_streak", "frozen", "blank", "timeout", "empty_ocr")
        kinds.forEach { kind ->
            val extra = when (kind) {
                "text" -> ", \"text\":\"x\""
                "fail_streak" -> ", \"count\":2"
                "frozen" -> ", \"frames\":5"
                else -> ""
            }
            val script = Script.parse(
                flowText = flowJson(),
                failureText = """{"schema":1,"failure":{"rules":[{"when":"$kind"$extra,"action":"stop"}]}}""",
            )
            expect("§2.2 when=$kind 能解析", script.failureRules.size == 1, "实际 ${script.failureRules.size}")
        }
    }

    private fun checkAllActionKinds() {
        val actions = listOf("relaunch", "retry", "skip", "dismiss", "stop", "wait")
        actions.forEach { action ->
            val script = Script.parse(
                flowText = flowJson(),
                failureText = """{"schema":1,"failure":{"rules":[{"when":"blank","action":"$action"}]}}""",
            )
            expect("§2.3 action=$action 能解析", script.failureRules.size == 1, "实际 ${script.failureRules.size}")
        }
    }

    private fun checkLegacyFailureShape() {
        val legacy = """{"schema":1,"failure":{"abort_after":2,"relaunch":true,"relaunch_rounds":3,
            "guard":{"blank":true,"frozen":true},"frozen_frames":5}}"""
        val script = Script.parse(flowText = flowJson(), failureText = legacy)
        expect("§2.2 老结构换算成 3 条规则", script.failureRules.size == 3, "实际 ${script.failureRules.size}")
        val first = script.failureRules.firstOrNull()
        expect(
            "老结构第一条是 fail_streak→relaunch",
            first?.whenDef is FailureWhen.FailStreak && first.action is FailureAction.Relaunch,
            "${first?.whenDef} / ${first?.action}",
        )
    }

    private fun checkLaunchParsed() {
        val launch = """{"schema":1,"launch":{"slots":["1号客户端","开始游戏"],
            "click_launcher":false,"launch_timeout_s":150,"click_mode":"post"}}"""
        val script = Script.parse(flowText = flowJson(), launchText = launch)
        val config = script.launch
        expect("§3 slots 解析 2 项", config?.slots?.size == 2, "${config?.slots}")
        expect("§3 click_launcher=false 生效", config?.clickLauncher == false)
        expect("§3 launch_timeout_s=150", config?.launchTimeoutSeconds == 150.0, "${config?.launchTimeoutSeconds}")
        expect("§3.4 click_mode 原样保留", config?.clickMode == "post", "${config?.clickMode}")
    }

    private fun checkUnknownLaunchKeysIgnored() {
        val launch = """{"schema":1,"launch":{"slots":["x"],"prefer_launcher":true,
            "game_exe":"E:\\FengYan\\fy.exe","launcher":"E:\\x.exe"}}"""
        val script = runCatching { Script.parse(flowText = flowJson(), launchText = launch) }
        expect("§3.5 未知键不抛异常", script.isSuccess, "${script.exceptionOrNull()?.message}")
        expect("§3.6 game_exe 不被采用", script.getOrNull()?.launch?.slots == listOf("x"))
    }

    private fun checkCancellableWaits() {
        var polls = 0
        val started = System.nanoTime()
        val waiting = runCatching { waitForCapture(5_000) { ++polls >= 2 } }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        expect("步骤等待在取消后及时结束",
            waiting.exceptionOrNull() is java.util.concurrent.CancellationException && elapsedMs < 2_000,
            "elapsedMs=$elapsedMs")

        var waitingForRule = false
        polls = 0
        var inputs = 0
        val guard = FailureGuard(listOf(FailureRule(FailureWhen.EmptyOcr, FailureAction.Wait(5.0)))) {
            if (it.startsWith("等待")) waitingForRule = true
        }
        val verdict = runCatching {
            guard.onStepFailure("timeout", emptyList(), null, emptyList(),
                relaunch = { inputs++ }, dismissPopup = { inputs++; true },
                shouldStop = { waitingForRule && ++polls >= 2 })
        }
        expect("兜底等待取消后不重试", verdict.exceptionOrNull() is java.util.concurrent.CancellationException)
        val cancelledGuard = FailureGuard(listOf(FailureRule(FailureWhen.EmptyOcr, FailureAction.Relaunch(1)))) {}
        runCatching {
            cancelledGuard.onStepFailure("timeout", emptyList(), null, emptyList(),
                relaunch = { inputs++ }, dismissPopup = { inputs++; true }, shouldStop = { true })
        }
        expect("已取消的任务不再触发重新启动或输入", inputs == 0)
    }

    private fun checkBlankAndFrozenVerdicts() {
        // 纯黑帧（字节几乎单一）应当被判成 blank
        val black = ByteArray(4096) { 0x00 }
        val guard = FailureGuard(
            listOf(FailureRule(FailureWhen.Blank, FailureAction.Stop)),
        ) { }
        val verdict = guard.onStepFailure(
            stepReason = "step_target_missing",
            blocks = emptyList(),
            frame = black,
            recentFrames = emptyList(),
            relaunch = {},
            dismissPopup = { false },
        )
        expect("§2.2 blank 命中 stop", verdict is FailureGuard.Verdict.Stop, "$verdict")

        val frozenGuard = FailureGuard(
            listOf(FailureRule(FailureWhen.Frozen(3), FailureAction.Stop)),
        ) { }
        val frozen = frozenGuard.onStepFailure(
            stepReason = "step_target_missing",
            blocks = emptyList(),
            frame = ByteArray(4096) { (it % 200).toByte() },
            recentFrames = listOf("a", "a", "a"),
            relaunch = {},
            dismissPopup = { false },
        )
        expect("§2.2 frozen 命中 stop", frozen is FailureGuard.Verdict.Stop, "$frozen")
    }

    // --- req-app-parity.md -------------------------------------------------

    /** §3：流程项 overrides 必须真的生效。 */
    private fun checkOverridesApplied() {
        val flow = buildFlow(
            blocks = """
                "click": {"label":"点","steps":[
                  {"name":"原始","action":"tap","match":{"by":"ocr","text":"原始文字"},"timeout":5.0}
                ]}
            """,
            flowBlocks = """[{"block":"click","overrides":{"text":"登录","timeout":12.0,"offset":[-58,0]}}]""",
        )
        val steps = Script.parse(flow).stepsOf("full")
        val tap = steps.firstOrNull { it.action == "tap" }
        expect("§3.5-1 overrides.text 生效", tap?.match?.text == "登录", "${tap?.match?.text}")
        expect("§3.5-2 overrides.timeout 生效", tap?.timeout == 12.0, "${tap?.timeout}")
        expect("§3.5-3 overrides.offset 生效", tap?.offset == (-58 to 0), "${tap?.offset}")
    }

    /** §3.5-6：白名单外的键必须报错，不静默忽略。 */
    private fun checkOverridesRejectedUnknownKey() {
        val flow = buildFlow(
            blocks = """ "click": {"label":"点","steps":[
                  {"name":"原始","action":"tap","match":{"by":"ocr","text":"x"}} ]} """,
            flowBlocks = """[{"block":"click","overrides":{"action":"shot"}}]""",
        )
        val result = runCatching { Script.parse(flow).stepsOf("full") }
        expect("§3.5-6 白名单外字段被拒绝", result.isFailure, "没有抛异常")
    }

    /** §3.5-4：同一个积木在两个流程项带不同 overrides，互不影响。 */
    private fun checkOverridesIsolatedPerFlowItem() {
        val flow = buildFlow(
            blocks = """ "click": {"label":"点","steps":[
                  {"name":"原始","action":"tap","match":{"by":"ocr","text":"原始"}} ]} """,
            flowBlocks = """[
                {"block":"click","overrides":{"text":"甲"}},
                {"block":"click","overrides":{"text":"乙"}}
            ]""",
        )
        val texts = Script.parse(flow).stepsOf("full").filter { it.action == "tap" }.map { it.match?.text }
        expect("§3.5-4 两项各自的 overrides 互不污染", texts == listOf("甲", "乙"), "$texts")
    }

    /** §3.2：`disabled:true` 禁用**前面最近**的同名项，本身不产生步骤。 */
    private fun checkDisabledDisablesPrevious() {
        val flow = buildFlow(
            blocks = """
                "open_bag": {"label":"开包","steps":[{"name":"开","action":"tap","match":{"by":"ocr","text":"背包"}}]},
                "close_bag": {"label":"关包","steps":[{"name":"关","action":"tap","match":{"by":"ocr","text":"关闭"}}]}
            """,
            flowBlocks = """["open_bag", {"block":"open_bag","disabled":true}, "close_bag"]""",
        )
        val names = Script.parse(flow).stepsOf("full").map { it.name }
        expect(
            "§3.2 disabled 关掉前面同名项（只剩 close_bag）",
            names == listOf("关"), "$names",
        )
    }

    /** §2.1：branch 及其子步骤能被解析。 */
    private fun checkBranchParsed() {
        val flow = buildFlow(
            blocks = """ "b1": {"label":"分支","steps":[
                  {"name":"判断","action":"branch","match":{"by":"ocr","text":"有没有"},
                   "then_steps":[{"name":"点确定","action":"tap","match":{"by":"ocr","text":"确定"}}],
                   "else_steps":[],
                   "then_to":"第3项","jump_to":"回","max_loops":2} ]} """,
            flowBlocks = """["b1"]""",
        )
        val step = Script.parse(flow).stepsOf("full").firstOrNull { it.action == "branch" }
        expect("§2.1 branch 被解析", step != null)
        expect("§2.1 then_steps 解析 1 步", step?.thenSteps?.size == 1, "${step?.thenSteps?.size}")
        expect("§2.1 else_steps 为空允许", step?.elseSteps?.isEmpty() == true)
        expect("§2.1 then_to 解析", step?.thenTo == "第3项", "${step?.thenTo}")
        expect("§2.1 jump_to / max_loops 解析", step?.jumpTo == "回" && step.maxLoops == 2)
    }

    /** §4：color 判据能解析，不再抛异常。 */
    private fun checkColorParsed() {
        val flow = buildFlow(
            blocks = """ "c1": {"label":"勾选","steps":[
                  {"name":"看勾","action":"check","match":{"by":"color","region":[488,421,508,440],
                   "bright_ratio_max":0.08,"brightness":120}} ]} """,
            flowBlocks = """["c1"]""",
        )
        val result = runCatching { Script.parse(flow).stepsOf("full") }
        val match = result.getOrNull()?.firstOrNull { it.action == "check" }?.match
        expect("§4 color 不再抛异常", result.isSuccess, "${result.exceptionOrNull()?.message}")
        expect("§4 color 参数解析正确",
            match?.by == "color" && match.brightness == 120 && match.brightRatioMax == 0.08f,
            "${match?.by}/${match?.brightness}/${match?.brightRatioMax}")
    }

    /** §4.3-2：region 非法要报错，不能静默当没命中。 */
    private fun checkColorInvalidRegionRejected() {
        val bad = org.json.JSONObject("""{"by":"color","region":[500,400,400,300]}""")
        val result = runCatching { Match.parse(bad) }
        expect("§4.3-2 非法 region 报错", result.isFailure, "没有抛异常")
    }

    /** §5：按键表能加载。 */
    private fun checkPressKeysLoaded() {
        val keymap = """{"game":"mhxzx","keys":{"bag":"b","menu":"esc"},"labels":{}}"""
        val script = Script.parse(flowJson(), keymapText = keymap)
        expect("§5 按键表加载 2 项", script.pressKeys.size == 2, "${script.pressKeys}")
        expect("§5 bag → b", script.pressKeys["bag"] == "b", "${script.pressKeys["bag"]}")
    }

    /** §5.3-2：没有按键表时行为不变。 */
    private fun checkPressKeysAbsentKeepsOldBehaviour() {
        val script = Script.parse(flowJson())
        expect("§5.3-2 无表时 pressKeys 为空", script.pressKeys.isEmpty(), "${script.pressKeys}")
        val broken = Script.parse(flowJson(), keymapText = "{不是json")
        expect("§5 坏表被忽略不抛异常", broken.pressKeys.isEmpty())
    }

    // --- 输入通道（studio input.android.mode 契约）-------------------------

    private fun flowWithInput(input: String): String = """
        {
          "schema": 2,
          "game": {"key":"mhxzx","name":"x","package":"com.pwrd.mzlite.laohu",
                   "activity":"a","width":720,"height":1280},
          "keymap": {},
          "blocks": {},
          "flows": {"full": {"label":"全量","blocks":[]}},
          "dismiss": [],
          "input": $input
        }
    """.trimIndent()

    /** studio 明确选了 Android 通道时，必须读到 `input.android.mode`。 */
    private fun checkAndroidInputModeRead() {
        val script = Script.parse(flowWithInput("""{"mode":"send","lock_cursor":true,"android":{"mode":"sendevent"}}"""))
        expect(
            "input.android.mode=sendevent 生效（不被 input.mode=send 盖掉）",
            script.inputMode == InputMode.SENDEVENT,
            "实际 ${script.inputMode}",
        )
        val shell = Script.parse(flowWithInput("""{"mode":"post","android":{"mode":"shell"}}"""))
        expect("input.android.mode=shell 生效", shell.inputMode == InputMode.SHELL, "实际 ${shell.inputMode}")
        val uinput = Script.parse(flowWithInput("""{"android":{"mode":"uinput"}}"""))
        expect("只有 android 段时 uinput 生效", uinput.inputMode == InputMode.UINPUT, "实际 ${uinput.inputMode}")
    }

    /**
     * 两个反例，说明"层级搞错"会怎样：
     * 设备上现存的就是 `{"mode":"send","lock_cursor":true}`——只有桌面值，
     * 没写 android 段，这必须落到 default，而不是被猜成 shell。
     */
    private fun checkDesktopOnlyFallsBackToAuto() {
        val legacy = Script.parse(flowWithInput("""{"mode":"send","lock_cursor":true}"""))
        expect(
            "只有桌面 mode=send 时按 auto（不瞎猜成 shell）",
            legacy.inputMode == InputMode.AUTO,
            "实际 ${legacy.inputMode}",
        )
        val post = Script.parse(flowWithInput("""{"mode":"post"}"""))
        expect("只有桌面 mode=post 时按 auto", post.inputMode == InputMode.AUTO, "实际 ${post.inputMode}")
        val none = Script.parse(flowJson())
        expect("完全没 input 段时按 auto", none.inputMode == InputMode.AUTO, "实际 ${none.inputMode}")
        val junk = Script.parse(flowWithInput("""{"android":{"mode":"telepathy"}}"""))
        expect("android.mode 写错时按 auto 且不崩", junk.inputMode == InputMode.AUTO, "实际 ${junk.inputMode}")
    }

    /** 造一份最小 flow.json，`blocks` 和 `flowBlocks` 是 JSON 片段。 */
    private fun buildFlow(blocks: String, flowBlocks: String): String = """
        {
          "schema": 2,
          "game": {"key":"mhxzx","name":"x","package":"com.pwrd.mzlite.laohu",
                   "activity":"a","width":720,"height":1280},
          "keymap": {},
          "blocks": { $blocks },
          "flows": {"full": {"label":"全量","blocks": $flowBlocks}},
          "dismiss": []
        }
    """.trimIndent()

    private fun flowJson(dismiss: String = "[]"): String = """
        {
          "schema": 2,
          "game": {"key":"mhxzx","name":"x","package":"com.pwrd.mzlite.laohu",
                   "activity":"a","width":720,"height":1280},
          "keymap": {},
          "blocks": {},
          "flows": {"full": {"label":"全量","blocks":[]}},
          "dismiss": $dismiss
        }
    """.trimIndent()
}
