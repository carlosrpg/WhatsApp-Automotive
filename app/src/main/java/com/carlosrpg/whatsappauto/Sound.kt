package com.carlosrpg.whatsappauto

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject

/**
 * Plays a page's sounds (voice messages, audio files, its own signals) for it, a chime first; a video keeps its own.
 * The browser engine plays on the car's media channel without asking for the sound's turn, which comes out barely
 * audible, and lowering the music lowers that whole channel. Here the sound goes where the navigation's voice goes,
 * asked for as a navigation app asks, and the music is lowered under it ([MusicLevel]). The page keeps its own (silenced) player and says what it does: [voice].
 */
class Sound(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { }.build()
    private val music = MusicLevel(context)
    /** The sound each account's page handed over last, by its address there. */
    private val loaded = HashMap<String, String>()
    private var player: MediaPlayer? = null
    private var playing: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val chimeTrack by lazy {
        val pcm = chimeSamples()
        AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(CHIME_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
            .also { it.write(pcm, 0, pcm.size) }
    }
    /** When the chime last played is over: no sound starts before. */
    private var chimeEnds = 0L

    /** What the page of [account] says of its player: "load" (the sound, once), "play" (from where, how fast, whether it starts now), "stop". */
    @Synchronized
    fun voice(account: String, msg: JSONObject) {
        try {
            when (msg.optString("what")) {
                "load" -> {
                    file(account).writeBytes(Base64.decode(msg.optString("audio"), Base64.DEFAULT))
                    loaded[account] = msg.optString("src")
                }
                "play" -> if (loaded[account] == msg.optString("src")) play(account, msg.optDouble("at", 0.0), msg.optDouble("rate", 1.0), msg.optBoolean("start"))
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

    private fun play(account: String, atSeconds: Double, rate: Double, starts: Boolean) {
        val chimes = starts && player == null
        // The music stays down from one sound, or one place in it, to the next.
        player?.let { runCatching { it.release() } }
        player = null
        audio.requestAudioFocus(request)
        music.lower()
        if (chimes) chime()
        val next = MediaPlayer()
        player = next
        playing = account
        next.setAudioAttributes(attributes)
        next.setOnCompletionListener { ended(it) }
        next.setOnErrorListener { it, what, _ -> Log.w(TAG, "voice message not played: $what"); ended(it); true }
        next.setDataSource(file(account).path)
        next.prepare()
        next.seekTo((atSeconds * 1000).toInt())
        main.postDelayed({ begin(next, rate) }, (chimeEnds - SystemClock.uptimeMillis()).coerceAtLeast(0))
    }

    /** The chime is over: [next] sounds, unless it was stopped or replaced meanwhile. */
    @Synchronized
    private fun begin(next: MediaPlayer, rate: Double) {
        if (player !== next) return
        // The speed last: setting it starts the player too.
        next.start()
        if (rate > 0 && rate != 1.0) runCatching { next.playbackParams = next.playbackParams.setSpeed(rate.toFloat()) }
    }

    @Synchronized
    private fun ended(which: MediaPlayer) {
        if (player === which) end()
    }

    /** Says a sound is coming, while the car lowers the others. Without it the sound still plays. */
    private fun chime() {
        try {
            chimeTrack.stop()
            chimeTrack.reloadStaticData()
            chimeTrack.play()
            chimeEnds = SystemClock.uptimeMillis() + CHIME_MS
        } catch (e: RuntimeException) {
            Log.w(TAG, "no chime", e)
        }
    }

    private fun end() {
        player?.let { runCatching { it.release() } }
        player = null
        playing = null
        audio.abandonAudioFocusRequest(request)
        music.restore()
    }

    private fun file(account: String) = File(context.cacheDir, "voice-$account")

    companion object {
        private const val TAG = "WaSound"
        private const val CHIME_RATE = 24_000
        private const val CHIME_LEVEL = 9_000.0
        /** The chime and a breath after it. */
        private const val CHIME_MS = 450L

        /** Two soft notes, 0.3 s, lower than the ones QuickSettings' assistant listens with. */
        internal fun chimeSamples(): ShortArray = listOf(659.3 to 0.12, 987.8 to 0.18).flatMap { (hz, seconds) ->
            val n = (CHIME_RATE * seconds).toInt()
            // A quick rise and a gentle fade, so neither note clicks.
            (0 until n).map { i ->
                val envelope = minOf(1.0, i / (CHIME_RATE * 0.005)) * (1.0 - i.toDouble() / n).let { it * it }
                (sin(2 * PI * hz * i / CHIME_RATE) * envelope * CHIME_LEVEL).toInt().toShort()
            }
        }.toShortArray()
    }
}
