package com.vmharvest.agent

/** 只接受自包含的标准 ONNX 推理图；ORT 负责张量类型、形状、算子和版本验证。 */
internal object ClassifierOnnx {
    fun validate(bytes: ByteArray) {
        var graphs = 0
        var irVersion = 0L
        var opsets = 0
        Reader(bytes, 0, bytes.size).fields { id, field ->
            when (id) {
                1 -> irVersion = field.integer()
                7 -> {
                    require(++graphs == 1)
                    graph(field.message())
                }
                8 -> {
                    opsets++
                    field.message().fields { tag, value -> if (tag == 1) standardDomain(value) }
                }
                20, 25, 26 -> error("需要单文件标准 ONNX 推理图")
            }
        }
        require(graphs == 1 && irVersion > 0 && opsets > 0) { "不是有效的 ONNX 模型" }
    }

    private fun standardDomain(field: Field) {
        val domain = field.message().text(16)
        require(domain.isEmpty() || domain == "ai.onnx") { "不支持自定义算子域" }
    }

    private fun graph(reader: Reader) {
        var inputs = 0
        var outputs = 0
        reader.fields { id, value ->
            when (id) {
                1 -> value.message().fields { tag, field ->
                    when (tag) {
                        5 -> field.message().fields { attribute, data ->
                            when (attribute) {
                                5, 10 -> tensor(data.message())
                                22, 23 -> sparseTensor(data.message())
                                6, 11 -> error("不支持嵌套控制流图")
                            }
                        }
                        7 -> standardDomain(field)
                    }
                }
                5 -> tensor(value.message())
                15 -> sparseTensor(value.message())
                11 -> inputs++
                12 -> outputs++
            }
        }
        require(inputs == 1 && outputs == 1) { "分类器必须只有一个输入和一个输出" }
    }

    private fun sparseTensor(reader: Reader) {
        reader.fields { id, field -> if (id == 1 || id == 2) tensor(field.message()) }
    }

    private fun tensor(reader: Reader) {
        reader.fields { id, field ->
            require(id != 13 && (id != 14 || field.integer() == 0L)) { "模型不能引用外部权重文件" }
        }
    }

    private class Field(val wire: Int, val value: Long, val nested: Reader?) {
        fun message(): Reader = requireNotNull(nested) { "无效的 ONNX 字段" }
        fun integer(): Long {
            require(wire == 0) { "无效的 ONNX 整数字段" }
            return value
        }
    }

    /** 只遍历 protobuf 字段边界，权重保留在原字节数组中。 */
    private class Reader(val bytes: ByteArray, var offset: Int, val end: Int) {
        fun text(max: Int): String {
            require(end - offset <= max) { "无效的 ONNX 算子域" }
            return String(bytes, offset, end - offset, Charsets.UTF_8)
        }

        private fun varint(): Long {
            var result = 0L
            for (shift in 0..63 step 7) {
                require(offset < end) { "ONNX 字段不完整" }
                val b = bytes[offset++].toInt() and 255
                require(shift != 63 || b <= 1) { "无效的 ONNX 整数" }
                result = result or ((b and 127).toLong() shl shift)
                if (b < 128) return result
            }
            throw IllegalArgumentException("无效的 ONNX 整数")
        }

        fun fields(visit: (Int, Field) -> Unit) {
            while (offset < end) {
                val tag = varint()
                require(tag in 8..0xffff_ffffL) { "无效的 ONNX 字段" }
                val wire = (tag and 7).toInt()
                val field = if (wire == 0) {
                    Field(wire, varint(), null)
                } else {
                    val len = when (wire) {
                        1 -> 8L
                        2 -> varint()
                        5 -> 4L
                        else -> throw IllegalArgumentException("无效的 ONNX 编码")
                    }
                    require(len in 0..(end - offset).toLong()) { "ONNX 字段越界" }
                    val start = offset
                    offset += len.toInt()
                    Field(wire, 0L, if (wire == 2) Reader(bytes, start, offset) else null)
                }
                visit((tag ushr 3).toInt(), field)
            }
        }
    }
}
