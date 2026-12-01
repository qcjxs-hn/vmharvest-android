package com.vmharvest.agent

import org.json.JSONObject
import java.io.File

/** 普通 Android JSON 脚本用目录标识、调度器编号、目标应用包三者确定身份。 */
object GameScripts {
    private val keyPattern = Regex("[a-z0-9_-]{2,32}")
    private val packagePattern = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")
    private val mobileAdapters = setOf(9001, 9004, 9005)

    data class Game(val key: String, val id: Int, val appPackage: String)

    fun validKey(key: String): Boolean = keyPattern.matches(key)

    fun describe(key: String, flow: JSONObject): Game {
        require(validKey(key)) { "游戏标识无效" }
        val game = flow.getJSONObject("game")
        require(game.optString("key") == key) { "脚本 game.key 与目录 $key 不一致" }
        require(!flow.has("python_flows") || flow.optJSONObject("python_flows")?.length() == 0) {
            "Android 仅支持普通 JSON 流程"
        }
        val flows = flow.optJSONObject("flows")
        require(flows != null && flows.keys().asSequence().any { flows.optJSONObject(it) != null }) {
            "脚本 $key 没有普通 JSON 流程"
        }
        val pkg = game.optString("package")
        require(packagePattern.matches(pkg) && !pkg.endsWith(".exe", ignoreCase = true)) {
            "脚本 $key 未指定有效的 Android 目标包名"
        }
        val declared = game.opt("dispatcher_game_id")?.toString()
        val id = if (declared == null || declared == "0") {
            if (key == AppConfig.DEFAULT_GAME_KEY) 9004 else 0
        } else {
            declared.toIntOrNull()?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("脚本 $key 的调度器游戏编号无效")
        }
        return Game(key, id, pkg)
    }

    fun installed(filesDir: File): List<Game> {
        val dirs = File(filesDir, "scripts").listFiles().orEmpty()
        return dirs.filter { validKey(it.name) && it.isDirectory }.mapNotNull { dir ->
            runCatching { describe(dir.name, JSONObject(File(dir, "flow.json").readText())) }.getOrNull()
        }.sortedBy { it.key }
    }

    fun resolve(filesDir: File, gameId: Int, explicitKey: String = ""): String {
        require(gameId in mobileAdapters) { "手机调度器不支持游戏编号 $gameId" }
        val candidates = installed(filesDir).filter { it.id == gameId }
        val matched = if (explicitKey.isBlank()) candidates else candidates.filter { it.key == explicitKey }
        require(matched.size == 1) { "game_id=$gameId 没有唯一匹配的已安装 Android 脚本" }
        return matched.single().key
    }

    fun canClaim(filesDir: File, selectedKey: String): Boolean {
        val installed = installed(filesDir)
        val selected = installed.firstOrNull { it.key == selectedKey } ?: return false
        return selected.id in mobileAdapters && installed.count { it.id == selected.id } == 1
    }
}
