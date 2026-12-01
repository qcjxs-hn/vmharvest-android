package com.vmharvest.agent

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.widget.Button
import android.widget.Toast
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

internal class SoftwareUpdate(private val activity: Activity, private val button: Button,
                             private val component: UpdateComponent = UpdateComponent.APP) {
    private val engine = component == UpdateComponent.CAPTURE_ENGINE
    private val label = if (engine) "采集引擎" else "软件"
    private var installedVersion: String? = null
    private var previousVersion: String? = null
    private var release: SoftwareRelease? = null
    private var origin = ""
    private var checked = -1L
    private var checking = false
    private var generation = 0L
    private fun address() = AppConfig(activity).softwareBaseUrl
    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    fun resumed() {
        SoftwareInstall.foreground = WeakReference(activity)
        if (!engine && SoftwareInstall.pending(activity)) {
            button.text = "查看待确认的软件更新"
            return
        }
        resumedLabel()
        val now = SystemClock.elapsedRealtime()
        if (origin != address() || checked < 0 || now - checked > 15 * 60_000) check(false)
    }
    fun paused() {
        if (SoftwareInstall.foreground.get() === activity) SoftwareInstall.foreground.clear()
    }
    fun click() {
        if (!engine && SoftwareInstall.pending(activity)) { SoftwareInstall.review(activity); return }
        if (origin != address()) { check(true); return }
        if (release == null) {
            if (engine && previousVersion != null) {
                AlertDialog.Builder(activity).setTitle("当前采集引擎 $installedVersion")
                    .setPositiveButton("检查更新") { _, _ -> check(true) }
                    .setNeutralButton("恢复上一版 $previousVersion") { _, _ -> confirmRollback() }
                    .setNegativeButton("关闭", null).show()
            } else check(true)
            return
        }
        val selected = checkNotNull(release)
        val offer = AlertDialog.Builder(activity).setTitle("更新${label}至 ${selected.version}？")
            .setMessage(if (engine) "当前引擎 ${installedVersion ?: "1.0.0"}。验证后从下一单开始使用。"
                else "将下载发布方签名的 APK，并由 Android 确认安装。")
            .setNegativeButton("稍后", null).setPositiveButton("下载并安装") { _, _ ->
                if (AgentService.taskActive) { message("采集或交付进行中，请在本单结束后重试"); return@setPositiveButton }
                if (!engine && !activity.packageManager.canRequestPackageInstalls()) {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                    message("授权后请再次点击下载并安装")
                } else if (SoftwareInstall.downloading.compareAndSet(false, true)) {
                    button.text = "正在下载${label}更新"
                    val ctx = activity.applicationContext
                    Thread {
                        val result = runCatching {
                            if (engine) {
                                val store = CaptureProgramStore(ctx.noBackupFilesDir)
                                AgentService.commitSoftwareWhenIdle(ctx.noBackupFilesDir) { check(!SoftwareInstall.pending(ctx)) { "软件更新等待系统确认" } }
                                val verified = store.prepare(selected)
                                AgentService.commitSoftwareWhenIdle(ctx.noBackupFilesDir) {
                                    check(!SoftwareInstall.pending(ctx)) { "软件更新等待系统确认" }
                                    store.activate(verified)
                                }
                            } else SoftwareInstall.prepare(ctx, selected)
                        }
                        SoftwareInstall.downloading.set(false)
                        activity.runOnUiThread {
                            if (!activity.isDestroyed && !activity.isFinishing) {
                                if (result.isSuccess && engine) {
                                    previousVersion = installedVersion
                                    installedVersion = selected.version
                                    release = null
                                    message("采集引擎 ${selected.version} 已就绪")
                                } else result.exceptionOrNull()?.let { message(it.message ?: "安装准备失败，可重试") }
                                resumedLabel()
                            }
                        }
                    }.start()
                } else message("已有更新正在准备")
            }
        if (engine && previousVersion != null)
            offer.setNeutralButton("恢复上一版 $previousVersion") { _, _ -> confirmRollback() }
        offer.show()
    }
    private fun confirmRollback() {
        val current = installedVersion ?: return
        val target = previousVersion ?: return
        AlertDialog.Builder(activity).setTitle("恢复采集引擎 $target？")
            .setMessage("当前为 $current，空闲时恢复已验证的上一版，从下一单生效。")
            .setNegativeButton("取消", null).setPositiveButton("恢复") { _, _ ->
                Thread {
                    val ctx = activity.applicationContext
                    val result = runCatching {
                        AgentService.commitSoftwareWhenIdle(ctx.noBackupFilesDir) {
                            check(!SoftwareInstall.pending(ctx)) { "软件更新等待系统确认" }
                            CaptureProgramStore(ctx.noBackupFilesDir).rollback(current, target)
                        }
                    }
                    activity.runOnUiThread {
                        if (!activity.isDestroyed && !activity.isFinishing) {
                            message(result.fold({ "已恢复采集引擎 $target" }, { it.message ?: "恢复失败" }))
                            check(false)
                        }
                    }
                }.start()
            }.show()
    }
    private fun resumedLabel() {
        button.text = when {
            !engine && SoftwareInstall.pending(activity) -> "查看待确认的软件更新"
            release != null -> "更新${label}至 ${release?.version}"
            engine && installedVersion != null -> "采集引擎 $installedVersion · 检查更新"
            else -> "检查${label}更新"
        }
    }
    private fun check(manual: Boolean) {
        val currentOrigin = address()
        if (checking && origin == currentOrigin) return
        checking = true
        origin = currentOrigin
        release = null
        val request = ++generation
        if (manual) button.text = "正在检查${label}更新"
        Thread {
            var prior: String? = null
            val installed = runCatching {
                if (engine) CaptureProgramStore(activity.noBackupFilesDir).let { store -> prior = store.previousVersion(); store.version() }
                else checkNotNull(SoftwareInstall.current(activity).versionName)
            }
            val result = installed.mapCatching { old ->
                SoftwareFeed.check(currentOrigin, component)?.takeIf { SoftwareFeed.isNewer(it.version, old) }
            }
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing || request != generation) return@runOnUiThread
                checking = false
                if (address() != currentOrigin) { check(false); return@runOnUiThread }
                checked = SystemClock.elapsedRealtime()
                installedVersion = installed.getOrNull()
                previousVersion = prior
                release = result.getOrNull()
                resumedLabel()
                if (manual) {
                    result.exceptionOrNull()?.let { message(it.message ?: "检查${label}更新失败") }
                    if (result.isSuccess && release == null) message("暂无可用的${label}新版")
                }
            }
        }.start()
    }
}

internal object SoftwareInstall {
    private const val PREF = "software_install"
    private const val ID = "session_id"
    private const val CHANNEL = "software_update"
    private const val NOTIFICATION = 2077
    var foreground: WeakReference<Activity> = WeakReference(null)
    val downloading = AtomicBoolean()
    private var confirmation: Pair<Int, Intent>? = null
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    internal fun current(ctx: Context): PackageInfo =
        ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    private fun identity(info: PackageInfo) = SoftwareIdentity(info.packageName, checkNotNull(info.versionName),
        info.longVersionCode, checkNotNull(info.signingInfo).apkContentsSigners.map { it.toCharsString() }.toSet(),
        !info.splitNames.isNullOrEmpty())
    fun pending(ctx: Context): Boolean {
        val p = prefs(ctx)
        val id = p.getInt(ID, -1)
        if (id < 0) return false
        if (ctx.packageManager.packageInstaller.getSessionInfo(id) != null) return true
        synchronized(this) { if (p.getInt(ID, -1) == id) p.edit().remove(ID).commit() }
        return false
    }
    fun prepare(ctx: Context, release: SoftwareRelease) {
        check(!pending(ctx)) { "已有软件安装等待确认" }
        AgentService.commitSoftwareWhenIdle(ctx.noBackupFilesDir) { }
        val file = File(ctx.cacheDir, "software-download.apk")
        try {
            release.copyVerified(file)
            val pm = ctx.packageManager
            val apk = checkNotNull(pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)) { "APK 无效或无法读取签名" }
            AgentService.commitSoftwareWhenIdle(ctx.noBackupFilesDir) {
                release.checkPackage(identity(current(ctx)), identity(apk))
                check(!pending(ctx)) { "已有软件安装等待确认" }
                val installer = pm.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(ctx.packageName); setSize(release.size)
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
                val id = installer.createSession(params)
                try {
                    installer.openSession(id).use { session ->
                        session.openWrite("base.apk", 0, release.size).use { out ->
                            file.inputStream().use { it.copyTo(out) }
                            session.fsync(out)
                        }
                        check(prefs(ctx).edit().putInt(ID, id).commit()) { "安装状态无法保存" }
                        val result = Intent(ctx, SoftwareInstallResult::class.java)
                        val flag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                        session.commit(PendingIntent.getBroadcast(ctx, id, result, PendingIntent.FLAG_UPDATE_CURRENT or flag).intentSender)
                    }
                } catch (e: Exception) {
                    runCatching { installer.abandonSession(id) }
                    synchronized(this) { if (prefs(ctx).getInt(ID, -1) == id) prefs(ctx).edit().remove(ID).commit() }
                    throw e
                }
            }
        } finally { file.delete() }
    }
    private fun launch(activity: Activity, intent: Intent) {
        activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    fun review(activity: Activity) {
        val id = prefs(activity).getInt(ID, -1)
        if (id < 0) return
        val dialog = AlertDialog.Builder(activity).setTitle("软件安装等待 Android 确认")
            .setNegativeButton("稍后", null)
            .setNeutralButton("取消本次安装") { _, _ ->
                runCatching { activity.packageManager.packageInstaller.abandonSession(id) }
                pending(activity)
            }
        confirmation?.takeIf { it.first == id }?.let { (_, intent) ->
            dialog.setPositiveButton("继续确认") { _, _ -> launch(activity, intent) }
        }
        dialog.show()
    }
    fun result(ctx: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || id != prefs(ctx).getInt(ID, -1)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            confirmation = id to confirm
            val activity = foreground.get()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                launch(activity, confirm)
            } else {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "软件更新", NotificationManager.IMPORTANCE_DEFAULT))
                val click = PendingIntent.getActivity(ctx, id, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                manager.notify(NOTIFICATION, Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("请确认采集端软件更新").setContentIntent(click).setAutoCancel(true).build())
            }
        } else {
            confirmation = null
            synchronized(this) { if (prefs(ctx).getInt(ID, -1) == id) prefs(ctx).edit().remove(ID).commit() }
            manager.cancel(NOTIFICATION)
            if (status != PackageInstaller.STATUS_SUCCESS)
                Toast.makeText(ctx, "软件安装未完成，可重新检查更新", Toast.LENGTH_LONG).show()
        }
    }
}

class SoftwareInstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { SoftwareInstall.result(context, intent) }
}
