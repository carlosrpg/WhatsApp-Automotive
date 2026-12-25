package com.carlosrpg.whatsappauto

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebNotification
import org.mozilla.geckoview.WebNotificationDelegate

/** The one Gecko runtime of the process and its built-in extension (assets/extension). Main thread only. */
@SuppressLint("StaticFieldLeak") // the application context
object Engine {
    private const val TAG = "WaEngine"

    /** WhatsApp Web is drawn this much larger than its desktop size: text and buttons read and hit at arm's length. */
    private const val SCALE = 1.6f

    private var runtime: GeckoRuntime? = null
    private var extension: WebExtension? = null
    /** What the browser may keep of what it downloads. */
    private const val CACHE_KB = 150 * 1024
    private val waiting = ArrayList<(WebExtension) -> Unit>()

    /** WhatsApp's own web notifications: what is left to go by when its page could not be listened to. */
    var onWebNotification: (title: String, text: String) -> Unit = { _, _ -> }

    @OptIn(ExperimentalGeckoViewApi::class) // the one way to set a preference
    fun runtime(context: Context): GeckoRuntime = runtime ?: GeckoRuntime.create(
        context.applicationContext,
        GeckoRuntimeSettings.Builder()
            .consoleOutput(BuildConfig.DEBUG)
            .remoteDebuggingEnabled(BuildConfig.DEBUG)
            .displayDensityOverride(context.resources.displayMetrics.density * SCALE)
            .doubleTapZoomingEnabled(false)
            .inputAutoZoomEnabled(false)
            .aboutConfigEnabled(false)
            .build(),
    ).also { created ->
        runtime = created
        // On Android, Gecko freezes a page nobody looks at: its timers stop. This page works for the service with the
        // screen closed: WhatsApp keeps its connection by timers, and so do we.
        GeckoPreferenceController.setGeckoPref("dom.suspend_inactive.enabled", false, GeckoPreferenceController.PREF_BRANCH_USER)
            .accept({ }, { Log.e(TAG, "the page will stop while the app is closed", it) })
        // Its cache would grow to half a gigabyte by itself. Not much smaller than this: a file over an eighth of it is not
        // kept, and WhatsApp's own largest scripts would be downloaded anew on every start.
        GeckoPreferenceController.setGeckoPref("browser.cache.disk.smart_size.enabled", false, GeckoPreferenceController.PREF_BRANCH_USER)
        GeckoPreferenceController.setGeckoPref("browser.cache.disk.capacity", CACHE_KB, GeckoPreferenceController.PREF_BRANCH_USER)
        // Once more: what the builder is given does not reach the pages, which then stay white at night.
        created.settings.preferredColorScheme = GeckoRuntimeSettings.COLOR_SCHEME_DARK
        created.webNotificationDelegate = object : WebNotificationDelegate {
            override fun onShowNotification(notification: WebNotification) =
                onWebNotification(notification.title.orEmpty(), notification.text.orEmpty())
            override fun onCloseNotification(notification: WebNotification) = Unit
        }
        created.webExtensionController.ensureBuiltIn("resource://android/assets/extension/", "car@whatsappauto.carlosrpg").accept({ ext ->
            extension = ext ?: return@accept
            waiting.forEach { it(ext) }
            waiting.clear()
        }, { Log.e(TAG, "the page extension did not install", it) })
    }

    /** Empties what the browser keeps of downloaded pages and pictures; not what a page itself stores, its sign-in above all. */
    fun clearCaches(context: Context) {
        runtime(context).storageController.clearData(StorageController.ClearFlags.ALL_CACHES)
    }

    /** Runs [action] once the extension is in: a page loaded before it would go without the car layout and the link to the app. */
    fun withExtension(context: Context, action: (WebExtension) -> Unit) {
        runtime(context)
        extension?.let(action) ?: waiting.add(action)
    }
}
