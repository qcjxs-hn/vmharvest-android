package com.vmharvest.pythonruntime

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.concurrent.atomic.AtomicBoolean

/** Each job gets a fresh OS process. Only the identically signed Agent can bind. */
class PythonRuntimeService : Service() {
    private val busy = AtomicBoolean()
    override fun onBind(intent: Intent?): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            enforceCallingPermission("com.vmharvest.agent.PYTHON_RUNTIME", "Agent signature required")
            data.enforceInterface("vmharvest.python.v1")
            when (code) {
                1 -> {
                    check(busy.compareAndSet(false, true)) { "Runtime already busy" }
                    val input = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    val output = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    Thread {
                        try {
                            if (!Python.isStarted()) Python.start(AndroidPlatform(this@PythonRuntimeService))
                            val read = ParcelFileDescriptor.AutoCloseInputStream(input)
                            val write = ParcelFileDescriptor.AutoCloseOutputStream(output)
                            read.use { incoming -> write.use { outgoing ->
                                Python.getInstance().getModule("collector_host").callAttr("run", incoming, outgoing, cacheDir.absolutePath)
                            } }
                        } finally { android.os.Process.killProcess(android.os.Process.myPid()) }
                    }.apply { name = "collector-python"; start() }
                    reply?.writeNoException()
                    return true
                }
                2 -> {
                    reply?.writeNoException()
                    Thread { android.os.Process.killProcess(android.os.Process.myPid()) }.start()
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }
}
