package com.vmharvest.agent

import org.json.JSONArray
import org.json.JSONObject

/** The portable program can compute integers. It has no device, filesystem or network API. */
internal class CaptureProgram private constructor(val version: String, private val functions: Map<String, Expr>) {
    fun evaluate(name: String, vararg inputs: Pair<String, Int>): Int {
        val args = inputs.toMap()
        require(inputs.size == args.size && args.keys == parameters.getValue(name)) { "引擎调用参数不符" }
        return functions.getValue(name).run(args)
    }

    private sealed interface Expr {
        fun run(args: Map<String, Int>): Int
        fun wire(): String
    }
    private class Number(val value: Int) : Expr {
        override fun run(args: Map<String, Int>) = value
        override fun wire() = value.toString()
    }
    private class Argument(val name: String) : Expr {
        override fun run(args: Map<String, Int>) = args.getValue(name).coerceIn(-LIMIT, LIMIT)
        override fun wire() = "\"$name\""
    }
    private class Operation(val op: String, val operands: List<Expr>) : Expr {
        override fun wire() = (listOf("\"$op\"") + operands.map { it.wire() }).joinToString(",", "[", "]")
        override fun run(args: Map<String, Int>): Int {
            val a = operands[0].run(args)
            if (op == "if") return operands[if (a != 0) 1 else 2].run(args)
            if (op == "not") return flag(a == 0)
            val b = operands[1].run(args)
            return when (op) {
                "+" -> (a + b).coerceIn(-LIMIT, LIMIT)
                "-" -> (a - b).coerceIn(-LIMIT, LIMIT)
                "*" -> (a.toLong() * b).coerceIn(-LIMIT.toLong(), LIMIT.toLong()).toInt()
                "//" -> Math.floorDiv(a, b)
                "min" -> minOf(a, b)
                "max" -> maxOf(a, b)
                "<" -> flag(a < b)
                "<=" -> flag(a <= b)
                "==" -> flag(a == b)
                "and" -> flag(a != 0 && b != 0)
                "or" -> flag(a != 0 || b != 0)
                else -> error("未知引擎指令")
            }
        }
    }

    companion object {
        private const val LIMIT = 1_000_000
        private val parameters = sortedMapOf(
            "capture_retry" to setOf("attempt", "transient", "cancelled"),
            "delivery_outcome" to setOf("images", "complete", "errors"),
            "mask_radius" to setOf("width", "minimum"),
            "upload_retry" to setOf("attempt", "transient")
        )
        private val versions = Regex("(0|[1-9][0-9]{0,5})(\\.(0|[1-9][0-9]{0,5})){2}")
        private val binary = setOf("+", "-", "*", "//", "min", "max", "<", "<=", "==", "and", "or")
        private fun flag(test: Boolean) = if (test) 1 else 0

        fun parse(bytes: ByteArray, expectedVersion: String): CaptureProgram {
            require(bytes.size <= 32768 && expectedVersion.matches(versions)) { "引擎包长度或版本无效" }
            val text = bytes.toString(Charsets.US_ASCII)
            // All valid strings are ASCII identifiers or operators without brackets.
            // Bound nesting before invoking Android's recursive JSON reader.
            var depth = 0
            for (ch in text) {
                if (ch == '[' || ch == '{') require(++depth <= 20)
                if (ch == ']' || ch == '}') require(--depth >= 0)
            }
            require(depth == 0)
            val body = JSONObject(text)
            require(body.get("abi") == 1 && body.get("version") == expectedVersion &&
                body.get("format") == "vmharvest.capture-engine")
            val table = body.getJSONObject("functions")
            val functions = parameters.mapValues { (name, args) ->
                var count = 0
                fun decode(value: Any, level: Int): Expr {
                    require(level <= 16 && ++count <= 128) { "引擎函数超出复杂度上限" }
                    return when (value) {
                        is Int -> { require(value in -LIMIT..LIMIT); Number(value) }
                        is String -> { require(value in args); Argument(value) }
                        is JSONArray -> {
                            val op = value.get(0) as? String ?: error("无效的引擎指令")
                            val arity = when (op) {
                                "not" -> 1
                                "if" -> 3
                                in binary -> 2
                                else -> error("未知引擎指令")
                            }
                            require(value.length() == arity + 1)
                            if (op == "//") require((value.get(2) as? Int ?: 0) in 1..LIMIT)
                            Operation(op, (1..arity).map { decode(value.get(it), level + 1) })
                        }
                        else -> error("无效的引擎表达式")
                    }
                }
                decode(table.get(name), 1)
            }
            val entries = functions.entries.joinToString(",") { "\"" + it.key + "\":" + it.value.wire() }
            val canonical = "{\"abi\":1,\"format\":\"vmharvest.capture-engine\",\"functions\":{" +
                entries + "},\"version\":\"" + expectedVersion + "\"}\n"
            require(canonical == text) { "引擎包必须使用发行编译器的规范编码" }
            return CaptureProgram(expectedVersion, functions)
        }
    }
}
