package com.carlosrpg.whatsappauto

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How much of the car's disk the app takes, and clearing what it can do without: WhatsApp's old messages, saved media
 * and search index (car.js's "trim"), and the browser's cache. Never a sign-in. Main thread only.
 */
class Storage(private val app: App) {
    private val _used = MutableStateFlow<Long?>(null)
    /** In bytes, as last measured; null before that. */
    val used: StateFlow<Long?> = _used.asStateFlow()
    private val _clearing = MutableStateFlow(false)
    val clearing: StateFlow<Boolean> = _clearing.asStateFlow()

    suspend fun measure() {
        _used.value = withContext(Dispatchers.IO) { sizeOf(app.dataDir) }
    }

    /** Clears now, for whoever's phone is here; the others' pages do it by themselves when theirs is. */
    fun clear() {
        if (_clearing.value) return
        _clearing.value = true
        app.scope.launch {
            // It shrinks bit by bit: seen to, so that minutes of it do not look stuck.
            val watch = launch { while (true) { measure(); delay(MEASURE_MS) } }
            try {
                Engine.clearCaches(app)
                app.hub.tidy()
            } finally {
                watch.cancel()
                _clearing.value = false
                measure()
            }
        }
    }

    companion object {
        private const val MEASURE_MS = 5_000L

        /** All files under [dir]; those that go meanwhile count for nothing. */
        internal fun sizeOf(dir: File): Long = dir.listFiles().orEmpty().sumOf {
            if (Files.isSymbolicLink(it.toPath())) 0L else if (it.isDirectory) sizeOf(it) else it.length()
        }
    }
}
