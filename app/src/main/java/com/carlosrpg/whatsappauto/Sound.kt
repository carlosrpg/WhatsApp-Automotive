package com.carlosrpg.whatsappauto

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Base64
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Plays a page's voice message for it. The browser engine plays on the car's media channel without asking for the
 * sound's turn, which comes out barely audible, and lowering the music lowers that whole channel. Here the sound goes
 * where the navigation's voice goes, asked for as a navigation app asks: the car lowers the music under it and brings
 * it back afterwards. The page keeps its own (silenced) player and says what it does: [voice].
 */
class Sound(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { }.build()
    /** The sound each account's page handed over last, by its address there. */
    private val loaded = HashMap<String, String>()
    private var player: MediaPlayer? = null
    private var playing: String? = null

    /** What the page of [account] says of its player: "load" (the sound, once), "play" (from where, how fast), "stop". */
    @Synchronized
    fun voice(account: String, msg: JSONObject) {
        try {
            when (msg.optString("what")) {
                "load" -> {
                    file(account).writeBytes(Base64.decode(msg.optString("audio"), Base64.DEFAULT))
                    loaded[account] = msg.optString("src")
                }
                "play" -> if (loaded[account] == msg.optString("src")) play(account, msg.optDouble("at", 0.0), msg.optDouble("rate", 1.0))
                else -> stop(account)
            }
        } catch (e: Exception) {
            // A sound the car can't play (or a full disk): nothing is heard, as nothing else can be done here.
            Log.w(TAG, "voice message not played", e)
            end()
        }
    }

    /** The page of [account] plays no more (it said so, or loaded anew). */
    @Synchronized
    fun stop(account: String) {
        if (playing == account) end()
    }

    private fun play(account: String, atSeconds: Double, rate: Double) {
        end()
        audio.requestAudioFocus(request)
        playing = account
        player = MediaPlayer().apply {
            setAudioAttributes(attributes)
            setOnCompletionListener { stop(account) }
            setOnErrorListener { _, what, _ -> Log.w(TAG, "voice message not played: $what"); stop(account); true }
            setDataSource(file(account).path)
            prepare()
            seekTo((atSeconds * 1000).toInt())
            if (rate > 0 && rate != 1.0) playbackParams = playbackParams.setSpeed(rate.toFloat())
            start()
        }
    }

    private fun end() {
        val was = player ?: return
        runCatching { was.release() }
        player = null
        playing = null
        audio.abandonAudioFocusRequest(request)
    }

    private fun file(account: String) = File(context.cacheDir, "voice-$account")

    private companion object {
        const val TAG = "WaSound"
    }
}
