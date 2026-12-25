package com.carlosrpg.whatsappauto

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * On from just before a call to its end. It gives the app the microphone while it is off screen, pauses the music (the
 * page plays the call without asking for the sound's turn) and shows the call as a notification, which QuickSettings
 * draws over any app with its "End call" button.
 */
class CallService : Service() {
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { }.build()
    private var following: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(app.hub.call.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        following?.cancel()
        following = app.scope.launch {
            var had = false
            app.hub.call.collectLatest { call ->
                if (call == null) {
                    if (!had) delay(WAIT_MS)
                    stopSelf()
                } else {
                    if (!had) audio.requestAudioFocus(focus)
                    had = true
                    getSystemService(NotificationManager::class.java).notify(ID, notification(call))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        following?.cancel()
        audio.abandonAudioFocusRequest(focus)
        super.onDestroy()
    }

    private fun notification(call: Call?): Notification {
        val builder = Notification.Builder(this, Notifier.CALLS).setSmallIcon(R.drawable.ic_chat).setOngoing(true)
        if (call == null) return builder.setContentTitle(getString(R.string.app_name)).build()
        val end = PendingIntent.getBroadcast(this, 0, Intent(ActionReceiver.HANG_UP, null, this, ActionReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        return builder.setCategory(Notification.CATEGORY_CALL).setContentTitle(call.name)
            .setContentText(getString(if (call.talking) R.string.call_on else R.string.call_going))
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_chat), getString(R.string.call_end), end).build())
            .build()
    }

    companion object {
        private const val ID = 3
        /** How long it waits for the call it was started for: the page may still be opening. */
        private const val WAIT_MS = 70_000L

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, CallService::class.java)) }.onFailure { Log.w("WaCall", "not started", it) }
        }
    }
}
