package com.vmharvest.agent

import android.content.Context
import java.io.Closeable
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Run optional page classification after saving a business image. Delivery owns the file's lifetime. */
internal class CaptureImageReview private constructor(
    private val model: ScreenshotClassifier.Snapshot, private val log: (String) -> Unit,
) : Closeable {
    companion object {
        private val worker = ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(8),
            { job -> Thread(job, "screenshot-classification").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } })
            .apply { allowCoreThreadTimeOut(true) }

        fun open(context: Context, log: (String) -> Unit): CaptureImageReview? =
            runCatching { ScreenshotClassifier.get(context).snapshot()?.let { CaptureImageReview(it, log) } }
                .onFailure { log("本单跳过截图分类：${it.javaClass.simpleName}") }.getOrNull()
    }

    private val references = AtomicInteger(1)
    private var reportedBusy = false

    fun offer(file: File) {
        val input = runCatching { file.inputStream() }.getOrNull() ?: return
        references.incrementAndGet()
        try {
            worker.execute {
                try {
                    input.use { model.classify(it) }?.let { log("业务截图 ${file.name} 分类为 $it") }
                } catch (e: Exception) {
                    log("截图分类失败：${e.javaClass.simpleName}")
                } finally {
                    close()
                }
            }
        } catch (_: RejectedExecutionException) {
            input.close()
            close()
            if (!reportedBusy) log("分类队列已满，优先交付原图")
            reportedBusy = true
        }
    }

    override fun close() {
        if (references.decrementAndGet() == 0) runCatching { model.close() }
    }
}
