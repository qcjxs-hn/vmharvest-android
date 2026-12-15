package com.vmharvest.agent

import android.content.Context
import android.content.SharedPreferences
import com.vmharvest.agent.engine.Script
import org.json.JSONObject
import java.io.File

/**
 * 脚本库：管理手机上**多份**脚本，并按规则选出这次该用哪份。
 *
 * 目录结构：
 * ```
 * {filesDir}/scripts/{gameKey}/
 *   flow.json          当前生效（最近一次推送）
 *   .version
 *   .manifest
 *   flows/             可选：多流程打包（配置端按需扩展）
 *     <name>.json
 * ```
 *
 * 选择规则（按优先级）：
 * 1. **任务带了脚本标识**（`config.script` / `config.flow_name`）→ 用指定的
 * 2. 否则用**界面上选过的**（持久化在 SharedPreferences）
 * 3. 都没有 → 用默认流程（`full`，没有就第一个）
 */
class ScriptLibrary(private val store: ScriptStore, private val prefs: SharedPreferences) {
    constructor(context: Context, gameKey: String) : this(
        ScriptStore(context.filesDir, gameKey),
        context.getSharedPreferences("vmharvest_scripts", Context.MODE_PRIVATE),
    )

    private val gameKey: String get() = store.gameKey

    /** 根目录（多脚本时在此扩展）。 */
    val root: File get() = store.root

    fun currentVersion(): String = store.currentVersion()

    /** 所有可用脚本名。目前只有主脚本 + flows/ 下的可选流程。 */
    fun available(): List<String> {
        val list = mutableListOf<String>()
        val main = store.currentJson()
        if (main != null) {
            val parsed = runCatching { Script.parse(main.toString()) }.getOrNull()
            if (parsed != null) {
                list.addAll(parsed.flowNames())
            } else {
                list.add("default")
            }
        }
        // 额外脚本文件
        File(root, "flows").listFiles { f -> f.name.endsWith(".json") }?.forEach {
            list.add(it.nameWithoutExtension)
        }
        return list.distinct()
    }

    /** 界面上选择的脚本名（持久化）。 */
    var preferred: String
        get() = prefs.getString("preferred_$gameKey", "") ?: ""
        set(value) {
            prefs.edit().putString("preferred_$gameKey", value.trim()).apply()
        }

    /**
     * 选出这次任务该跑的脚本/流程名。
     *
     * @param taskConfig 任务下发时的 config（来自调度器 claim）
     */
    fun selectFor(taskConfig: JSONObject): Selection {
        val available = runCatching { available() }.getOrDefault(emptyList())

        // 1) 任务指定
        val fromTask = taskConfig.optString("script").trim()
            .ifBlank { taskConfig.optString("flow_name").trim() }
            .ifBlank { taskConfig.optString("flow").trim() }
        if (fromTask.isNotEmpty()) {
            return Selection(fromTask, "任务指定")
        }
        // 2) 界面选择（持久化）——必须仍然存在于当前脚本里，
        //    否则是一份过期偏好（换过脚本 / 存进过草稿流程），不能用。
        val picked = preferred
        if (picked.isNotEmpty() && (available.isEmpty() || available.contains(picked))) {
            return Selection(picked, "界面选择")
        }
        // 3) 默认
        val main = store.currentJson()
        val fallback = main?.let { runCatching { Script.parse(it.toString()) }.getOrNull() }
            ?.defaultFlowName()
            .orEmpty()
            .ifBlank { "full" }
        return Selection(fallback, "默认")
    }

    data class Selection(val name: String, val source: String)

    /**
     * 载入脚本。先看 `flows/<name>.json`，没有再退回主 `flow.json`。
     *
     * @return 解析好的脚本，或失败原因
     */
    data class Loaded(val script: Script, val json: JSONObject, val pythonSource: String? = null)

    fun selectAndLoad(taskConfig: JSONObject, expectedId: Int): Pair<Selection, Loaded> =
        synchronized(store.ioLock) {
            val selection = selectFor(taskConfig)
            val loaded = loadForTask(selection).getOrThrow()
            require(GameScripts.describe(gameKey, loaded.json).id == expectedId) {
                "脚本当前声明的游戏编号与任务不一致"
            }
            selection to loaded
        }

    fun load(selection: Selection): Result<Script> = loadForTask(selection).map { it.script }

    fun loadForTask(selection: Selection): Result<Loaded> = runCatching {
        synchronized(store.ioLock) {
            val main = store.current() ?: error("本地没有脚本（版本 ${currentVersion()}）")
            val mainJson = JSONObject(main)
            val identity = GameScripts.describe(gameKey, mainJson)
            require(selection.name.isNotBlank() && selection.name.none { it == '/' || it == '\\' || it.isISOControl() }) {
                "无效的流程标识"
            }
            val extra = File(File(root, "flows"), "${selection.name}.json")
            val extraText = if (extra.isFile) extra.readText(Charsets.UTF_8) else null
            val text = extraText ?: main
            val json = extraText?.let { JSONObject(it) } ?: mainJson
            require(GameScripts.describe(gameKey, json) == identity) { "流程目标与本游戏不一致" }
            val script = Script.parse(
                flowText = text,
                failureText = store.sidecar("failure.json"),
                launchText = store.sidecar("launch.json"),
                keymapText = store.sidecar("keymap.$gameKey.json"),
            )
            require(selection.name in script.flowNames()) { "脚本 $gameKey 中没有流程 ${selection.name}" }
            val manifest = File(root, ".manifest").takeIf { it.isFile }?.let { JSONObject(it.readText()) }
            if (PythonFlowPackage.descriptors(json).length() > 0) {
                val relative = if (extraText == null) "flow.json" else "flows/${selection.name}.json"
                require(manifest?.optString(relative) == DispatcherClient.sha256(text.toByteArray(Charsets.UTF_8))) {
                    "Python 流程主文件与发布清单不符"
                }
            }
            val python = PythonFlowPackage.verify(root, json, manifest, selection.name)
            require(python != null || script.stepsOf(selection.name).isNotEmpty()) { "流程 ${selection.name} 没有可执行的 JSON 步骤" }
            Loaded(script, json, python)
        }
    }
}
