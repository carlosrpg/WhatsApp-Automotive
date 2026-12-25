package com.carlosrpg.whatsappauto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSession.TextInputDelegate
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import kotlin.coroutines.resume

/** Where an account's page is. LIMITED: signed in, but WhatsApp's page could not be listened to (it changed). */
enum class PageState { LOADING, OFFLINE, LOGIN, LIMITED, READY }

/** What the page shows: the chat list, or the conversation [chat] called [name]; [panel]: settings, a contact or the like over it. */
data class PageView(val inChat: Boolean = false, val panel: Boolean = false, val chat: String = "", val name: String = "")

class WaException(message: String) : Exception(message)

/**
 * One account's WhatsApp Web, with or without a screen: the service keeps it open in the background, and the chat
 * screen shows the same page. Its storage is the account's own (Gecko's context id). Main thread only.
 */
class WaSession(private val context: Context, val account: String, private val onEvent: (WaSession, JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    val gecko = GeckoSession(
        GeckoSessionSettings.Builder()
            .contextId(account)
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP) // a phone is sent to the app store instead
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .suspendMediaWhenInactive(true)
            .build()
    )
    private val _state = MutableStateFlow(PageState.LOADING)
    val state: StateFlow<PageState> = _state.asStateFlow()
    private val _view = MutableStateFlow(PageView())
    val view: StateFlow<PageView> = _view.asStateFlow()
    /** WhatsApp modules the page script looked for and did not find, for the status screen. */
    var missing = ""
        private set
    /** By how many seconds the car's clock is ahead of WhatsApp's, as last told; for the status screen. */
    var clockAhead = 0L
    private val _tidying = MutableStateFlow(false)
    /** The page is clearing out old messages. */
    val tidying: StateFlow<Boolean> = _tidying.asStateFlow()
    /** When it last began to, in ms since the car started; 0 for not yet. */
    var tidied = 0L
        private set
    /** When this page last began to load, in ms since the car started. */
    var opened = SystemClock.elapsedRealtime()
        private set

    private var port: WebExtension.Port? = null
    private var closed = false
    private var watched = false
    /** A call is on, or being placed: a page let to sleep would lose its sound, and is not given the microphone. */
    var calling = false
        set(value) {
            field = value
            pace()
        }
    private var retryMs = FIRST_RETRY_MS
    private var nextId = 0
    private val pending = HashMap<Int, CancellableContinuation<JSONObject?>>()
    private val reload = Runnable { if (!closed) load() }

    /** When a text box on the page was last touched; see [QuietKeyboard]. */
    private var boxTouched = 0L
    private var keyboardAsked = 0L

    /**
     * The keyboard comes up for a touch on a text box only, never because WhatsApp put its cursor in one, which it does
     * with every chat it opens. Everything else is Gecko's own handling.
     */
    private inner class QuietKeyboard(private val own: TextInputDelegate) : TextInputDelegate {
        override fun showSoftInput(session: GeckoSession) {
            keyboardAsked = SystemClock.uptimeMillis()
            showIfTouched()
        }
        /** The page's word of the touch and Gecko's request come by different ways, in either order. */
        fun showIfTouched() {
            val since = SystemClock.uptimeMillis() - BOX_TOUCH_MS
            if (boxTouched < since || keyboardAsked < since) return
            keyboardAsked = 0
            own.showSoftInput(gecko)
        }
        override fun hideSoftInput(session: GeckoSession) = own.hideSoftInput(session)
        override fun restartInput(session: GeckoSession, reason: Int) = own.restartInput(session, reason)
        override fun updateSelection(session: GeckoSession, start: Int, end: Int, compositionStart: Int, compositionEnd: Int) =
            own.updateSelection(session, start, end, compositionStart, compositionEnd)
        override fun updateExtractedText(session: GeckoSession, request: ExtractedTextRequest, text: ExtractedText) = own.updateExtractedText(session, request, text)
        override fun updateCursorAnchorInfo(session: GeckoSession, info: CursorAnchorInfo) = own.updateCursorAnchorInfo(session, info)
    }

    private val keyboard = QuietKeyboard(gecko.textInput.delegate)

    init {
        gecko.textInput.setDelegate(keyboard)
        gecko.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) = revive("crashed")
            override fun onKill(session: GeckoSession) = revive("was killed")
        }
        gecko.navigationDelegate = object : GeckoSession.NavigationDelegate {
            // Only WhatsApp is ever shown here: a link in a message is not followed while driving.
            override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                val ours = Uri.parse(request.uri).host == Uri.parse(BuildConfig.WHATSAPP_URL).host
                return GeckoResult.fromValue(if (ours) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? = null
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                Log.w(TAG, "load failed (${error.code}), again in $retryMs ms")
                _state.value = PageState.OFFLINE
                main.removeCallbacks(reload)
                main.postDelayed(reload, retryMs)
                retryMs = (retryMs * 2).coerceAtMost(MAX_RETRY_MS)
                return null
            }
        }
        gecko.permissionDelegate = object : PermissionDelegate {
            override fun onContentPermissionRequest(session: GeckoSession, perm: ContentPermission): GeckoResult<Int> = GeckoResult.fromValue(
                when (perm.permission) {
                    // Storage that may be evicted would sign the account out.
                    PermissionDelegate.PERMISSION_PERSISTENT_STORAGE, PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION,
                    PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE, PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> ContentPermission.VALUE_ALLOW
                    else -> ContentPermission.VALUE_DENY
                }
            )
            override fun onAndroidPermissionsRequest(session: GeckoSession, permissions: Array<out String>?, callback: PermissionDelegate.Callback) =
                if (permissions.orEmpty().all(::granted)) callback.grant() else callback.reject()
            // The microphone, for voice messages; never the camera.
            override fun onMediaPermissionRequest(
                session: GeckoSession, uri: String, video: Array<out PermissionDelegate.MediaSource>?,
                audio: Array<out PermissionDelegate.MediaSource>?, callback: PermissionDelegate.MediaCallback,
            ) {
                val mic = audio?.firstOrNull()
                if (mic != null && video.isNullOrEmpty() && granted(Manifest.permission.RECORD_AUDIO)) callback.grant(null, mic) else callback.reject()
            }
        }
    }

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun open() {
        gecko.open(Engine.runtime(context))
        // It works for the service with no screen attached: not the first process to be killed for memory.
        gecko.setPriorityHint(GeckoSession.PRIORITY_HIGH)
        watched(context.app.hub.let { it.visible && it.showing === this })
        Engine.withExtension(context) { ext ->
            if (closed) return@withExtension
            gecko.webExtensionController.setMessageDelegate(ext, messages, "car")
            load()
        }
    }

    /** Whether someone is looking at this page. WhatsApp must not think so otherwise: the phone would fall silent. */
    fun watched(yes: Boolean) {
        watched = yes
        gecko.setFocused(yes)
        pace()
    }

    /**
     * A page nobody looks at is given little to do, which is right once it is up and makes it half as slow again
     * to load (measured on WhatsApp's own page): while it loads it runs at full pace, looked at or not.
     */
    private fun pace() = gecko.setActive(watched || calling || _state.value == PageState.LOADING || _state.value == PageState.OFFLINE)

    private fun load() {
        if (_state.value != PageState.OFFLINE) _state.value = PageState.LOADING
        opened = SystemClock.elapsedRealtime()
        pace()
        gecko.loadUri(BuildConfig.WHATSAPP_URL)
    }

    private fun revive(what: String) {
        if (closed) return
        Log.w(TAG, "page $what: loading it again")
        dropPort()
        _state.value = PageState.LOADING
        pace()
        main.post { if (!closed) { if (gecko.isOpen) load() else open() } }
    }

    fun close() {
        closed = true
        main.removeCallbacks(reload)
        dropPort()
        gecko.close()
    }

    private fun dropPort() {
        port = null
        _tidying.value = false
        _view.value = PageView()
        pending.values.toList().also { pending.clear() }.forEach { if (it.isActive) it.resume(null) }
    }

    private val messages = object : WebExtension.MessageDelegate {
        override fun onConnect(newPort: WebExtension.Port) {
            // Only WhatsApp's own page, never a frame in it.
            if (!newPort.sender.isTopLevel) return
            dropPort()
            port = newPort
            newPort.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    if (port === this@WaSession.port) (message as? JSONObject)?.let(::received)
                }
                override fun onDisconnect(port: WebExtension.Port) { if (port === this@WaSession.port) dropPort() }
            })
            post("style", JSONObject().put("on", context.app.accounts.carLayout.value))
        }
    }

    private fun received(msg: JSONObject) {
        when (msg.optString("event")) {
            "reply" -> pending.remove(msg.optInt("id", -1))?.let { if (it.isActive) it.resume(msg) }
            "state" -> {
                retryMs = FIRST_RETRY_MS
                missing = msg.optJSONArray("missing")?.let { a -> (0 until a.length()).joinToString { a.getString(it) } }.orEmpty()
                _state.value = when (msg.optString("state")) {
                    "ready" -> PageState.READY
                    "limited" -> PageState.LIMITED
                    "login" -> PageState.LOGIN
                    else -> PageState.LOADING
                }
                pace()
                Log.i(TAG, "${_state.value}, ${SystemClock.elapsedRealtime() - opened} ms after the page began to load")
            }
            "trimmed" -> _tidying.value = false
            "box" -> {
                boxTouched = SystemClock.uptimeMillis()
                keyboard.showIfTouched()
            }
            "view" -> _view.value = PageView(msg.optString("view") == "chat", msg.optBoolean("panel"), msg.optString("chat"), msg.optString("name"))
        }
        onEvent(this, msg)
    }

    /** Sends a command that needs no answer. */
    fun post(cmd: String, args: JSONObject = JSONObject()) {
        port?.postMessage(args.put("cmd", cmd))
    }

    /** One of car.js's commands, and its result. Throws a [WaException] when the page refuses, is gone or stays silent. */
    suspend fun ask(cmd: String, args: JSONObject = JSONObject()): JSONObject {
        val to = port ?: throw WaException("not_ready")
        val id = nextId++
        val reply = withTimeoutOrNull(ANSWER_MS) {
            suspendCancellableCoroutine { waiting ->
                pending[id] = waiting
                to.postMessage(args.put("cmd", cmd).put("id", id))
            }
        }
        pending.remove(id)
        if (reply == null) throw WaException("no_answer")
        if (!reply.optBoolean("ok")) {
            Log.w(TAG, "$cmd failed: ${reply.optString("error")}; missing ${reply.opt("missing")}")
            throw WaException(reply.optString("error"))
        }
        return reply.optJSONObject("result") ?: JSONObject()
    }

    /** Has the page drop its old messages and search index, and its saved media: all of it, or only when it is [all] too much. */
    suspend fun tidy(all: Boolean) {
        // Before asking: with little to do, the page may be done before its answer is read. And whatever comes of it, the next is hours away.
        _tidying.value = true
        tidied = SystemClock.elapsedRealtime()
        try {
            ask("trim", JSONObject().put("all", all))
        } catch (e: WaException) {
            _tidying.value = false
            throw e
        }
    }

    fun restart(why: String = "did not answer") = revive(why)

    /** The net is back. */
    fun online() {
        if (closed || _state.value != PageState.OFFLINE) return
        main.removeCallbacks(reload)
        load()
    }

    // Last, so that everything above exists: with the extension already in, the page starts right here.
    init { open() }

    private companion object {
        const val TAG = "WaSession"
        const val BOX_TOUCH_MS = 1_500L
        const val ANSWER_MS = 25_000L
        const val FIRST_RETRY_MS = 10_000L
        const val MAX_RETRY_MS = 60_000L
    }
}
