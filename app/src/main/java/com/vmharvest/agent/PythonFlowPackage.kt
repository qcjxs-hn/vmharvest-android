package com.vmharvest.agent

import org.json.JSONObject
import java.io.File
import java.nio.charset.CodingErrorAction

/** Same python-v1 descriptor and SHA-256 checks as the desktop flow package. */
internal object PythonFlowPackage {
    fun descriptors(tree: JSONObject): JSONObject {
        if (!tree.has("python_flows")) return JSONObject()
        val sources = requireNotNull(tree.optJSONObject("python_flows")) { "python_flows 必须是对象" }
        sources.keys().forEach { name ->
            require(name.matches(Regex("[a-z][a-z0-9_]{0,47}"))) { "Python 流程名无效" }
            val source = sources.getJSONObject(name)
            require(source.optString("runtime") == "python-v1" && source.optString("path") == "python_flows/$name.py") {
                "Python 流程路径或 runtime 无效"
            }
            tree.optJSONObject("flows")?.optJSONObject(name)?.let { flow ->
                require((flow.optJSONArray("blocks")?.length() ?: 0) == 0 &&
                    flow.keys().asSequence().all { it in setOf("label", "description", "blocks") }) {
                    "Python 流程与同名 JSON 流程冲突"
                }
            }
        }
        return sources
    }

    fun verify(root: File, tree: JSONObject, manifest: JSONObject?, name: String? = null): String? {
        val sources = descriptors(tree)
        var selected: String? = null
        sources.keys().forEach { key ->
            val relative = sources.getJSONObject(key).getString("path")
            val file = File(root, relative)
            require(file.canonicalFile == File(root.canonicalFile, relative) && file.isFile && file.length() in 1..65539) {
                "Python 源文件缺失、越界或超过 64 KiB"
            }
            val data = file.readBytes()
            require(manifest != null && manifest.optString(relative) == DispatcherClient.sha256(data)) {
                "Python 源文件与发布清单不符"
            }
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(data)).toString().removePrefix("\uFEFF")
            require(text.toByteArray().size <= 65536) { "Python 源文件超过 64 KiB" }
            if (key == name) selected = text
        }
        return selected
    }
}
