package com.vmharvest.agent

import java.net.SocketException
import java.net.SocketTimeoutException
import java.io.EOFException
import java.util.concurrent.CancellationException

/** Only completed business images and transport outcomes enter these four decision points. */
class CaptureDecisions internal constructor(private val program: CaptureProgram? = null) {
    val version: String get() = program?.version ?: "1.0.0"

    fun frame(cancelled: () -> Boolean, capture: () -> ByteArray): ByteArray {
        var attempt = 1
        while (true) {
            if (cancelled()) throw CancellationException("cancel_requested")
            try { return capture() } catch (failure: FrameUnavailable) {
                val stopped = cancelled()
                if (stopped) throw CancellationException("cancel_requested")
                if (!failure.transient || attempt >= 3 || program?.evaluate("capture_retry",
                        "attempt" to attempt, "transient" to 1, "cancelled" to 0) != 1) throw failure
                attempt++
            }
        }
    }
    fun maskRadius(width: Int, minimum: Int): Int {
        val value = program?.evaluate("mask_radius", "width" to width, "minimum" to minimum) ?: minimum
        return value.coerceIn(minimum, minimum + 16)
    }
    fun retryUpload(attempt: Int, failure: Exception?): Boolean {
        if (attempt >= 3) return false
        val transient = when (failure) {
            null -> true // Upload returned, but the server's new manifest still requests this exact image.
            is DispatcherClient.DispatchException -> failure.httpStatus in setOf(408, 425, 429) || failure.httpStatus in 500..599
            is SocketTimeoutException, is SocketException, is EOFException, is java.net.UnknownHostException -> true
            else -> false
        }
        return transient && (program?.evaluate("upload_retry", "attempt" to attempt, "transient" to 1) ?: if (attempt < 2) 1 else 0) == 1
    }
    fun delivery(images: Int, complete: Boolean, errors: Int): Int {
        val full = complete && errors == 0 && images > 0
        val original = if (images == 0) 0 else if (full) 2 else 1
        val result = program?.evaluate("delivery_outcome", "images" to images, "complete" to (if (full) 1 else 0),
            "errors" to errors) ?: original
        return if (images == 0) 0 else if (full && result == 2) 2 else 1
    }
}

internal class FrameUnavailable(val transient: Boolean, message: String) : IllegalStateException(message)
