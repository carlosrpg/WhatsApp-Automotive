package com.carlosrpg.whatsappauto

import android.app.Notification
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Keeps the process, and with it the [Hub], running from boot on. */
class MessageService : Service() {
    override fun onCreate() {
        super.onCreate()
        startForeground(1, Notification.Builder(this, Notifier.SERVICE).setSmallIcon(R.drawable.ic_chat).setContentTitle(getString(R.string.service_running)).build())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, MessageService::class.java)) }.onFailure { Log.w("WaService", "not started", it) }
        }
    }
}

/** Boot and app update: [App] starts everything, so being woken is enough. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}

/** The notifications' own buttons. Not exported: only their PendingIntents reach it. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == HANG_UP) {
            context.app.scope.launch { context.app.hub.hangUp() }
            return
        }
        val account = intent.getStringExtra(Notifier.EXTRA_ACCOUNT) ?: return
        val chat = intent.getStringExtra(Notifier.EXTRA_CHAT) ?: return
        if (intent.action == DISMISSED) return context.app.notifier.dismissed(account, chat)
        val args = JSONObject().put("chat", chat)
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString()?.trim()
        if (intent.action == REPLY && text.isNullOrEmpty()) return
        val done = goAsync()
        context.app.scope.launch {
            try {
                when (intent.action) {
                    REPLY -> context.app.hub.ask("send", args.put("text", text), account)
                    MUTE -> context.app.hub.ask("mute", args, account)
                    else -> context.app.hub.ask("read", args, account)
                }
            } catch (e: WaException) {
                Log.w("WaAction", "${intent.action}: ${e.message}")
            } finally {
                done.finish()
            }
        }
    }

    companion object {
        const val REPLY = "com.carlosrpg.whatsappauto.NOTIFICATION_REPLY"
        const val READ = "com.carlosrpg.whatsappauto.NOTIFICATION_READ"
        const val MUTE = "com.carlosrpg.whatsappauto.NOTIFICATION_MUTE"
        const val DISMISSED = "com.carlosrpg.whatsappauto.NOTIFICATION_DISMISSED"
        const val HANG_UP = "com.carlosrpg.whatsappauto.HANG_UP"
        const val TEXT = "text"
    }
}
