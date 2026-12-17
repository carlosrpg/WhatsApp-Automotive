package com.carlosrpg.whatsappauto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Each account's own WhatsApp profile picture, by account id; kept on disk, so it is there before WhatsApp opens. Main thread only. */
class Faces(private val app: App) {
    private val folder = File(app.filesDir, "faces").apply { mkdirs() }
    private val _all = MutableStateFlow(
        folder.listFiles().orEmpty().mapNotNull { f -> BitmapFactory.decodeFile(f.path)?.let { f.name to it } }.toMap()
    )
    val all: StateFlow<Map<String, Bitmap>> = _all.asStateFlow()

    fun update(account: String, url: String) {
        app.scope.launch {
            val picture = withContext(Dispatchers.IO) { runCatching { download(url) }.getOrNull() } ?: return@launch
            // Removed while the picture was on its way.
            if (app.accounts.list.value.none { it.id == account }) return@launch
            _all.value += account to picture
            withContext(Dispatchers.IO) { File(folder, account).outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
    }

    fun remove(account: String) {
        _all.value -= account
        File(folder, account).delete()
    }

    companion object {
        private const val PICTURE_PX = 192

        /** A profile picture, from WhatsApp's own servers only; its address is signed, so no sign-in goes with it. Blocking. */
        fun download(url: String): Bitmap? {
            val u = URL(url)
            if (u.protocol != "https" || !u.host.endsWith(".whatsapp.net")) return null
            val c = u.openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 5_000
                c.readTimeout = 5_000
                val full = c.inputStream.use(BitmapFactory::decodeStream) ?: return null
                return Bitmap.createScaledBitmap(full, PICTURE_PX, PICTURE_PX, true)
            } finally {
                c.disconnect()
            }
        }
    }
}
