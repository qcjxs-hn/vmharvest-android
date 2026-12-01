package com.vmharvest.agent

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 可选的整图业务归档分类器。模型和分类均留在本机。 */
class ScreenshotClassifier private constructor(private val directory: File) {
    companion object {
        private const val SIDE = 224
        private const val PLANE = SIDE * SIDE
        private const val MODEL_LIMIT = 64 * 1024 * 1024
        private val labels = arrayOf("inventory", "role_info", "other")
        private val inputShape = longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong())
        private val outputShape = longArrayOf(1, 3)
        private val deadline = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "screenshot-classifier-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private var instance: ScreenshotClassifier? = null

        @Synchronized
        fun get(context: Context): ScreenshotClassifier =
            instance ?: ScreenshotClassifier(File(context.applicationContext.noBackupFilesDir, "screenshot-classifier"))
                .also { instance = it }

        private fun open(bytes: ByteArray): Snapshot {
            ClassifierOnnx.validate(bytes)
            val env = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                options.addConfigEntry("session.load_model_format", "ONNX")
                env.createSession(bytes, options)
            }
            try {
                val input = session.inputInfo.entries.singleOrNull()
                val output = session.outputInfo.entries.singleOrNull()
                fun matches(info: TensorInfo?, shape: LongArray): Boolean =
                    info != null && info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(shape)
                require(input != null && matches(input.value.info as? TensorInfo, inputShape)) {
                    "需要一个 float32 输入 [1,3,224,224]"
                }
                require(output != null && matches(output.value.info as? TensorInfo, outputShape)) {
                    "需要一个 float32 输出 [1,3]"
                }
                return Snapshot(env, session, input.key)
            } catch (error: Throwable) {
                session.close()
                throw error
            }
        }
    }

    private val active = File(directory, "model.onnx")
    private val edits = Any()
    val installed: Boolean get() = active.isFile

    /** 阻塞操作，调用方在工作线程执行并关闭输入流。 */
    fun install(source: InputStream) = synchronized(edits) {
        require(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法创建模型目录" }
        val staged = File.createTempFile("import-", ".tmp", directory)
        try {
            FileOutputStream(staged).use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    require(count > 0) { "无法读取模型" }
                    total += count
                    require(total <= MODEL_LIMIT) { "模型超过 64 MiB" }
                    out.write(buffer, 0, count)
                }
                require(total > 0) { "模型为空" }
                out.fd.sync()
            }
            open(staged.readBytes()).use { it.predict(FloatArray(3 * PLANE)) }
            synchronized(this) {
                Files.move(staged.toPath(), active.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            }
            Unit
        } catch (error: OutOfMemoryError) {
            throw IllegalArgumentException("内存不足，无法加载此模型", error)
        } finally {
            staged.delete()
        }
    }

    fun remove() {
        synchronized(edits) { synchronized(this) { Files.deleteIfExists(active.toPath()) } }
    }

    /** 冻结本任务开始时的模型。替换或移除不影响已取得的快照。 */
    fun snapshot(): Snapshot? {
        return try {
            val bytes = synchronized(this) {
                if (!installed || active.length() !in 1..MODEL_LIMIT.toLong()) return null
                active.readBytes()
            }
            open(bytes)
        } catch (error: Exception) {
            null
        } catch (error: OutOfMemoryError) {
            null
        }
    }

    class Snapshot internal constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val inputName: String,
    ) : Closeable {
        private var closed = false

        /** PNG 由调用方关闭，只输出归档标签。 */
        @Synchronized
        fun classify(png: InputStream): String? {
            if (closed) return null
            return try {
                predict(pixels(png))
            } catch (error: Exception) {
                null
            } catch (error: OutOfMemoryError) {
                null
            }
        }

        internal fun predict(pixels: FloatArray): String {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), inputShape).use { tensor ->
                OrtSession.RunOptions().use { options ->
                    var finished = false
                    val timeout = deadline.schedule({
                        synchronized(options) {
                            if (!finished) options.setTerminate(true)
                        }
                    }, 5, TimeUnit.SECONDS)
                    try {
                        session.run(mapOf(inputName to tensor), options).use { result ->
                            val output = result[0] as OnnxTensor
                            require(output.info.type == OnnxJavaType.FLOAT && output.info.shape.contentEquals(outputShape))
                            val scores = output.floatBuffer
                            require(scores.remaining() == 3) { "输出必须包含三个概率" }
                            val probabilities = FloatArray(3).also { scores.get(it) }
                            require(probabilities.all { it.isFinite() && it in 0f..1f } &&
                                    abs(probabilities.sum() - 1f) <= 0.001f) { "模型输出必须是归一化概率" }
                            return labels[probabilities.indices.maxBy { probabilities[it] }]
                        }
                    } finally {
                        synchronized(options) { finished = true }
                        timeout.cancel(false)
                    }
                }
            }
        }

        private fun pixels(png: InputStream): FloatArray {
            val stream = BufferedInputStream(png)
            stream.mark(24)
            val header = ByteArray(24)
            DataInputStream(stream).readFully(header)
            val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
            val fields = ByteBuffer.wrap(header)
            require(signature.indices.all { header[it] == signature[it] } && fields.getInt(8) == 13 &&
                    fields.getInt(12) == 0x49484452) { "需要 PNG 截图" }
            val width = fields.getInt(16)
            val height = fields.getInt(20)
            require(width in 1..16384 && height in 1..16384 && width.toLong() * height <= 48_000_000)
            stream.reset()
            val options = BitmapFactory.Options().apply {
                inScaled = false
                inSampleSize = 1
                while (maxOf(width, height) / inSampleSize > 1024) inSampleSize *= 2
            }
            val src = requireNotNull(BitmapFactory.decodeStream(stream, null, options))
            try {
                val target = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
                try {
                    val scale = SIDE.toFloat() / maxOf(width, height)
                    val left = (SIDE - width * scale) / 2
                    val top = (SIDE - height * scale) / 2
                    Canvas(target).apply {
                        drawColor(Color.BLACK)
                        drawBitmap(src, null, RectF(left, top, SIDE - left, SIDE - top),
                            Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                    val rgb = IntArray(PLANE)
                    target.getPixels(rgb, 0, SIDE, 0, 0, SIDE, SIDE)
                    val input = FloatArray(3 * PLANE)
                    for (i in rgb.indices) {
                        input[i] = Color.red(rgb[i]) / 255f
                        input[PLANE + i] = Color.green(rgb[i]) / 255f
                        input[2 * PLANE + i] = Color.blue(rgb[i]) / 255f
                    }
                    return input
                } finally {
                    target.recycle()
                }
            } finally {
                src.recycle()
            }
        }

        @Synchronized
        override fun close() {
            if (!closed) {
                closed = true
                session.close()
            }
        }
    }
}
