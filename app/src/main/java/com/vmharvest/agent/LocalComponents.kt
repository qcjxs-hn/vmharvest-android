package com.vmharvest.agent

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/** Optional components are visible to operators; weights are imported as data, never executable code. */
internal object LocalComponents {
    const val IMPORT_MODEL=1301
    fun show(activity: Activity) {
        val python=activity.packageManager.checkSignatures(activity.packageName,"com.vmharvest.pythonruntime")==
            android.content.pm.PackageManager.SIGNATURE_MATCH
        val root=File(activity.getExternalFilesDir(null),"offline-ai")
        val model=File(root,"model.gguf");val projection=File(root,"mmproj.gguf")
        val native=File(activity.applicationInfo.nativeLibraryDir,"libvmharvest_llama.so").isFile
        val config=AppConfig(activity)
        MaterialAlertDialogBuilder(activity).setTitle("本地运行组件")
            .setMessage("Python：${if(python) "已安装同签名运行时" else "请单独安装 Python 运行时 APK"}\n"+
                "模型引擎：${if(native) "已就绪" else "未包含"}\n"+
                "模型权重：${if(model.isFile && projection.isFile) "已导入" else "待导入两个 GGUF 文件"}\n\n"+
                "权重单独存储，不增加 APK 体积。视觉推理需要至少 3200 MiB 可用内存。\n"+
                "异常分析：${if(config.localAiOnFailure) "已启用" else "未启用"}；仅保存分析，不自动执行模型建议。")
            .setPositiveButton("导入模型文件") { _,_ ->
                activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type="*/*";addCategory(Intent.CATEGORY_OPENABLE)
                },IMPORT_MODEL)
            }
            .setNeutralButton(if(config.localAiOnFailure) "停用异常分析" else "启用异常分析") { _,_ ->
                config.localAiOnFailure=!config.localAiOnFailure
            }.setNegativeButton("关闭",null).show()
    }

    fun import(activity: Activity,uri: Uri,report: (String)->Unit) {
        if(AgentService.taskActive) { report("任务执行中，请结束后再导入模型");return }
        val name=activity.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0) else ""
        }.orEmpty()
        if(!name.endsWith(".gguf",true)) { report("请选择 GGUF 模型文件");return }
        val target=if(name.startsWith("mmproj",true)) "mmproj.gguf" else "model.gguf"
        Thread {
            val result=runCatching {
                val root=File(requireNotNull(activity.getExternalFilesDir(null)),"offline-ai").apply { mkdirs() }
                val temp=File.createTempFile(".model-",".tmp",root)
                try {
                    requireNotNull(activity.contentResolver.openInputStream(uri)).use { input ->
                        temp.outputStream().use { out ->
                            val header=ByteArray(4);check(input.read(header)==4 && header.contentEquals("GGUF".toByteArray())) { "GGUF 文件头无效" }
                            out.write(header);val buffer=ByteArray(1024*1024);var total=4L
                            while(true) { val n=input.read(buffer);if(n<0) break
                                total+=n;require(total<=4L*1024*1024*1024) { "单个权重文件超过 4 GiB" };out.write(buffer,0,n) }
                            out.fd.sync()
                        }
                    }
                    check(temp.renameTo(File(root,target))) { "无法保存模型" }
                } finally { temp.delete() }
            }
            activity.runOnUiThread { report(result.fold({ "已导入 $target" }, { "模型导入失败：${it.javaClass.simpleName}" })) }
        }.start()
    }
}
