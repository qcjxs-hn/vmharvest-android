package com.vmharvest.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机（和 app 更新后）自动拉起无人值守服务。
 *
 * 需要用户一次性授权两个东西，否则收不到这些广播：
 * - `RECEIVE_BOOT_COMPLETED` 普通权限（manifest 里声明即可）
 * - 部分 ROM 还要手动打开「自启动」开关
 *
 * 另外 app 必须至少被手动启动过一次，Android 才会把 BOOT_COMPLETED 广播给它
 * （除非应用被用户"强制停止"，那种情况下系统会阻止一切自启，只能再手动点开）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val config = AppConfig(context)
        if (!config.autoStartOnBoot) {
            Log.i(AgentService.TAG, "开机自启已关闭，跳过：$action")
            return
        }
        Log.i(AgentService.TAG, "收到 $action，拉起无人值守服务")
        AgentService.start(context)
    }
}
