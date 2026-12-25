package com.carlosrpg.whatsappauto

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Turns the car's media volume down under a voice, and back up after it. Asking for audio focus is not enough on this
 * car: its own lowering is off with "lower the media volume" off in the sound settings, and goes down to a fixed level
 * (5 of 31) when on, which is no change for music already that low. What it was is kept in storage, so an app killed
 * meanwhile puts it back when it starts again.
 */
class MusicLevel(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val kept = context.getSharedPreferences("music-level", Context.MODE_PRIVATE)

    init { restore() }

    @Synchronized
    fun lower() {
        if (kept.contains(WAS)) return
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val low = lowered(now)
        if (low >= now) return
        kept.edit().putInt(WAS, now).putInt(LOW, low).commit()
        set(low)
    }

    /** Back to what it was, unless the driver has turned it up meanwhile. */
    @Synchronized
    fun restore() {
        if (!kept.contains(WAS)) return
        val was = kept.getInt(WAS, 0)
        val low = kept.getInt(LOW, 0)
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) <= low) set(was)
        kept.edit().clear().commit()
    }

    // No flag: the car shows no volume bar.
    private fun set(level: Int) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }.onFailure { Log.w("MusicLevel", "media volume not changed", it) }
    }

    companion object {
        private const val WAS = "was"
        private const val LOW = "low"

        /** Two fifths of [level]: clearly behind a voice, still heard. */
        internal fun lowered(level: Int): Int = if (level <= 1) level else (level * 2 / 5).coerceAtLeast(1)
    }
}
