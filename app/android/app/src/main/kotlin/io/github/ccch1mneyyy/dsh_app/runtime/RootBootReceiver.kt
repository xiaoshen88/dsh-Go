package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 「Root 支持 › 开机自动启动」: after a boot (and after this app is replaced), start
 * the engine through the same chroot launch, which goes through `su -c`.
 *
 * Nothing happens unless the person turned both the master switch and this one on
 * in the first-run 引导 page. `su` itself still asks the root manager for consent the
 * first time; a denial leaves the engine unstarted, which is visible in the app.
 */
class RootBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            -> Unit
            else -> return
        }
        if (!RootSupport.bootStart(context.applicationContext)) return
        val app = context.applicationContext
        // BOOT_COMPLETED is one of the exemptions that may start a foreground service.
        runCatching {
            RuntimeController.get(app).start(
                emptyMap(),
                phoneStorage = LaunchStart.phoneStorage(app),
                mode = null,
                visualReplies = LaunchStart.visualReplies(app),
            )
        }
        if (RootSupport.daemon(app)) RootWatchdogService.start(app)
    }
}
