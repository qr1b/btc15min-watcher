package app.paper15.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.paper15.Paper15App

/** Restarts the bot after a reboot or app update if it was left on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as Paper15App
        if (app.container.settings.value.botEnabled) {
            runCatching { BotService.start(context) }
        }
    }
}
