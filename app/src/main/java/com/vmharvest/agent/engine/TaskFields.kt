package com.vmharvest.agent.engine

import org.json.JSONObject
import java.util.Locale

/** A task-local snapshot; never mutate the installed script or print field values. */
class TaskFields(private val values: Map<String, String> = emptyMap(),
                 private val code: (() -> String)? = null) {
    private val placeholder = Regex("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}")
    fun get(key: String): String? = values[key.lowercase(Locale.ROOT)]
    fun expand(text: String): String = placeholder.replace(text) { token ->
        val key = token.groupValues[1].lowercase(Locale.ROOT)
        val value = if (key in setOf("code", "sms_code", "login_code", "verification_code")) code?.invoke() else values[key]
        require(!value.isNullOrEmpty()) { "任务字段未提供：$key" }
        value
    }

    private fun expandJson(value: Any?): Any? = when(value) {
        is String -> expand(value)
        is org.json.JSONArray -> org.json.JSONArray().also { result ->
            for(i in 0 until value.length()) result.put(expandJson(value.opt(i)))
        }
        is JSONObject -> JSONObject().also { result -> value.keys().forEach { key -> result.put(key,expandJson(value.opt(key))) } }
        else -> value
    }

    fun apply(step: Step): Step {
        fun match(value: Match?) = value?.copy(text = expand(value.text))
        val dynamic = step.dynamicField.lowercase(Locale.ROOT)
        val value = if (dynamic.isEmpty()) null else values[dynamic]
        val input = step.action in setOf("input", "input_by_ocr")
        return step.copy(
            options = step.options?.let { expandJson(it) as JSONObject },
            text = expand(if (input && !value.isNullOrEmpty()) value else step.text),
            inputValue = expand(if (input && !value.isNullOrEmpty()) value else step.inputValue),
            match = match(if (!input && !value.isNullOrEmpty()) step.match?.copy(text = value) else step.match),
            expect = match(step.expect), whenMatch = match(step.whenMatch), unless = match(step.unless),
            fallbackText = expand(step.fallbackText), afterText = expand(step.afterText),
            thenSteps = step.thenSteps.map { child -> child.copy(dynamicField=child.dynamicField.ifBlank { step.dynamicField }) },
            elseSteps = step.elseSteps.map { child -> child.copy(dynamicField=child.dynamicField.ifBlank { step.dynamicField }) },
        )
    }

    companion object {
        fun from(config: JSONObject, script: JSONObject, code: (() -> String)? = null): TaskFields {
            val result = mutableMapOf<String, String>()
            script.optJSONObject("game")?.optJSONArray("fields")?.let { fields ->
                for (i in 0 until fields.length()) fields.optJSONObject(i)?.let { field ->
                    val key = field.optString("key").lowercase(Locale.ROOT)
                    if (key.isNotBlank()) result[key] = field.optString("default", "")
                }
            }
            fun collect(obj: JSONObject?) { obj?.keys()?.forEach { key ->
                val value = obj.opt(key)
                if (value is String || value is Number || value is Boolean) {
                    if (value.toString().isNotEmpty()) result[key.lowercase(Locale.ROOT)] = value.toString()
                }
            } }
            collect(config)
            collect(config.optJSONObject("base_info"))
            if (result["server"].isNullOrEmpty()) result["server_name"]?.let { result["server"] = it }
            return TaskFields(result.toMap(), code)
        }
    }
}
