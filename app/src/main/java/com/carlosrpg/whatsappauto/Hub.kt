package com.carlosrpg.whatsappauto

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A voice call with [name], on [account]'s WhatsApp; [talking] once it was answered. */
data class Call(val account: String, val name: String, val talking: Boolean)

/**
 * Who may use what: opens the page of every account whose phone is connected, keeps the others shut except for a
 * short sign-in refresh now and then, and lets messages out only for connected ones. Everything that shows, reads or
 * sends a message goes through [unlocked], so there is one lock. Main thread only.
 */
class Hub(private val app: App) {
    private val _sessions = MutableStateFlow<Map<String, WaSession>>(emptyMap())
    val sessions: StateFlow<Map<String, WaSession>> = _sessions.asStateFlow()

    /** What is on screen, as account to chat, the chat empty for the list. A conversation that shows needs no notification. */
    var onScreen: Pair<String, String>? = null

    /** The app's screen is open and in front. Told by the activity itself: its drawing code, which sets [onScreen], stops with the screen. */
    var visible = false
        set(value) {
            field = value
            showing?.watched(value)
        }

    /** The page on the app's screen, or the last one that was. */
    var showing: WaSession? = null
        set(value) {
            if (field !== value) field?.watched(false)
            field = value
            value?.watched(visible)
        }

    /** The account whose sign-in is being refreshed with its phone away. */
    /** The voice call going out or on, if any. */
    private val _call = MutableStateFlow<Call?>(null)
    val call: StateFlow<Call?> = _call.asStateFlow()

    private var refreshing: String? = null
    private val closing = HashMap<String, Job>()
    /** The accounts unlocked at the last look. */
    private var here = emptySet<String>()
    /** For how many checks in a row a page has been loading. */
    private val loading = HashMap<String, Int>()
    /** The page opened ahead for the person being added. */
    private var spare: String? = null

    /** What became of the last messages, without a word of them: the People page shows it, for when one did not arrive. */
    private val _trail = MutableStateFlow<List<String>>(emptyList())
    val trail: StateFlow<List<String>> = _trail.asStateFlow()

    private fun note(what: String) {
        Log.i(TAG, what)
        // The same again takes the line's place: when it last happened.
        val before = _trail.value.let { if (it.lastOrNull()?.substringAfter(' ') == what) it.dropLast(1) else it }
        _trail.value = (before + "${DateFormat.format("HH:mm:ss", System.currentTimeMillis())} $what").takeLast(TRAIL)
    }

    fun start() {
        Engine.onWebNotification = ::webNotification
        // The browser takes seconds to start: now, not when the first page is wanted.
        Engine.runtime(app)
        // The net is back: a page that failed to load tries again now, not when its wait is over.
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                app.scope.launch { sessions.value.values.forEach { it.online() } }
            }
        })
        app.scope.launch {
            // Only who is here and which accounts exist: an account's other changes (lastAlive) do not matter.
            combine(app.accounts.list.map { l -> l.map { it.id to it.device } }.distinctUntilChanged(), app.bluetooth.connected) { _, _ -> }
                .collect { reconcile() }
        }
        app.scope.launch { app.accounts.carLayout.collect { on -> sessions.value.values.forEach { it.post("style", JSONObject().put("on", on)) } } }
        app.scope.launch {
            delay(FIRST_CHECK_MS)
            while (true) {
                app.bluetooth.refresh()
                keepAlive()
                delay(CHECK_MS)
            }
        }
    }

    fun isUnlocked(account: Account) = app.bluetooth.connected.value.any { it.address == account.device }

    /** Each account's page, without its name: for the log of whoever asked and got nothing. */
    fun describe(): String = app.accounts.list.value.joinToString { a ->
        val page = sessions.value[a.id]
        (if (isUnlocked(a)) "open " else "locked ") + (page?.state?.value ?: "no page") + page?.missing.orEmpty().let { if (it.isEmpty()) "" else " missing $it" }
    }.ifEmpty { "no account" }

    /** The accounts whose phone is connected right now. */
    fun unlocked(): List<Account> = app.accounts.list.value.filter(::isUnlocked)

    private fun reconcile() {
        val accounts = app.accounts.list.value
        val before = here
        val now = SystemClock.elapsedRealtime()
        here = unlocked().map { it.id }.toSet()
        here.forEach { id ->
            closing.remove(id)?.cancel()
            app.accounts.update(id) { it.here(now) }
            openPage(id)
            // Its link blinked: its notifications went with it, and the page, still open, will not tell again by itself.
            if (id !in before) app.scope.launch { catchUp(id) }
        }
        // Its gap counts from when it left, not from the last check.
        (before - here).forEach { id -> app.accounts.update(id) { it.copy(hereLast = now) } }
        for (id in sessions.value.keys - here) {
            if (id == spare) continue
            // Locked at once: nothing of it stays on show. The page itself gets a moment, as a phone's link can blink.
            app.notifier.clear(id)
            when {
                accounts.none { it.id == id } -> closePage(id)
                id != refreshing && id !in closing -> closing[id] = app.scope.launch {
                    delay(CLOSE_DELAY_MS)
                    closing.remove(id)
                    closePage(id)
                }
            }
        }
    }

    private fun openPage(id: String): WaSession = sessions.value[id]
        ?: WaSession(app, id, ::onEvent).also { _sessions.value = sessions.value + (id to it) }

    private fun closePage(id: String) {
        val session = sessions.value[id] ?: return
        _sessions.value = sessions.value - id
        session.close()
        calling(session, null)
    }

    /**
     * Opens, ahead of time, the page the next person added will get: WhatsApp's code to scan is there by the time
     * they have picked their phone, instead of loading from then on. Nobody's page until someone is added.
     */
    fun prepare() {
        spare = app.accounts.nextId().also(::openPage)
    }

    /** The adding is over. */
    fun unprepare() {
        val id = spare ?: return
        spare = null
        // WhatsApp's code is only good for a while: a page that has waited long gets a new one.
        sessions.value[id]?.takeIf { SystemClock.elapsedRealtime() - it.opened > SPARE_FRESH_MS }?.restart("has waited long")
        reconcile() // with nobody added, the page goes
    }

    fun remove(account: Account) {
        app.accounts.remove(account.id)
        app.faces.remove(account.id)
        app.notifier.clear(account.id)
        closing.remove(account.id)?.cancel()
        closePage(account.id)
        Engine.runtime(app).storageController.clearDataForSessionContext(account.id)
    }

    // --- keeping the sign-ins alive -----------------------------------------------------------------------------

    /**
     * Shows what is unread since the phone paired and has no notification: whatever way it got lost (the
     * link blinked, the page or this app started again, an event never came), it is back within one check.
     * False when the page did not answer.
     */
    private suspend fun catchUp(id: String): Boolean {
        val account = unlocked().firstOrNull { it.id == id } ?: return true
        val session = sessions.value[id]?.takeIf { it.state.value == PageState.READY } ?: return true
        val answer = try {
            session.ask("unread", JSONObject().put("maxAge", (SystemClock.elapsedRealtime() - account.hereSince + CLOCK_SLACK_MS) / 1000))
        } catch (e: WaException) {
            note("unread not listed: ${e.message}")
            return e.message != "no_answer"
        }
        session.clockAhead = answer.optLong("now").takeIf { it > 0 }?.let { System.currentTimeMillis() / 1000 - it } ?: 0
        val found = answer.getJSONArray("messages")
        for (i in 0 until found.length()) arrived(Incoming.of(id, found.getJSONObject(i)))
        return true
    }

    private fun arrived(message: Incoming) {
        val account = unlocked().firstOrNull { it.id == message.account } ?: return
        // A page syncing after the phone connected, or kept open a moment after it left, also reports what came while away.
        if (!account.cameWhileHere(message.age, SystemClock.elapsedRealtime())) return note("message: from before the phone came")
        // Only the conversation itself, open and in front, shows a message as it arrives: the list still gets a notification.
        val seen = visible && onScreen == message.account to message.chat
        if (seen) {
            if (app.notifier.seen(message)) note("message: on screen")
        } else if (app.notifier.show(message)) note("message: notified")
    }

    private suspend fun keepAlive() {
        val now = SystemClock.elapsedRealtime()
        unlocked().forEach { account -> app.accounts.update(account.id) { it.here(now) } }
        // Open pages hold their own connection; asked something so one that hangs is noticed and loaded again.
        sessions.value.values.toList().forEach { session ->
            val id = session.account
            when (session.state.value) {
                PageState.READY -> if (catchUp(id)) {
                    alive(id)
                    if (tidyDue(session.opened, session.tidied, now)) app.scope.launch { tidy(session, all = false) }
                } else if (!session.calling) session.restart()
                PageState.LOADING -> {
                    loading[id] = (loading[id] ?: 0) + 1
                    if (loading[id] == STUCK_CHECKS) session.restart()
                    if (loading[id]!! < STUCK_CHECKS) return@forEach
                }
                else -> Unit
            }
            loading.remove(id)
        }
        // On its own, one at a time: it takes minutes, and with the checks held up that long a phone here would seem to have left.
        if (refreshing != null) return
        val due = keepAliveDue(app.accounts.list.value, app.bluetooth.connected.value.map { it.address }.toSet(), System.currentTimeMillis()) ?: return
        app.scope.launch { refresh(due) }
    }

    /** Opens [account]'s page for a moment, silently, so WhatsApp sees the linked device in use. */
    private suspend fun refresh(account: Account) {
        Log.i(TAG, "refreshing the sign-in of ${account.id}")
        refreshing = account.id
        try {
            closing.remove(account.id)?.cancel()
            val session = openPage(account.id)
            val state = withTimeoutOrNull(REFRESH_WAIT_MS) { session.state.first { it == PageState.READY || it == PageState.LIMITED || it == PageState.LOGIN } }
            Log.i(TAG, "refresh of ${account.id}: $state")
            if (state == PageState.READY || state == PageState.LIMITED) delay(REFRESH_STAY_MS) // messages sync meanwhile
            // No internet: again in KEEP_ALIVE_RETRY_MS rather than on every check.
            else if (state == null) app.accounts.update(account.id) { it.copy(lastAlive = System.currentTimeMillis() - KEEP_ALIVE_MS + KEEP_ALIVE_RETRY_MS) }
        } finally {
            refreshing = null
            if (unlocked().none { it.id == account.id }) closePage(account.id)
        }
    }

    private suspend fun tidy(session: WaSession, all: Boolean) {
        try {
            if (!session.tidying.value) session.tidy(all)
        } catch (e: WaException) {
            note("old messages not cleared: ${e.message}")
        }
    }

    /** Clears old messages and saved media of everyone here; returns once their pages are done. */
    suspend fun tidy() {
        val pages = unlocked().mapNotNull { sessions.value[it.id] }.filter { it.state.value == PageState.READY }
        pages.forEach { tidy(it, all = true) }
        pages.forEach { page -> withTimeoutOrNull(TIDY_WAIT_MS) { page.tidying.first { !it } } }
    }

    private fun alive(id: String) = app.accounts.update(id) { it.copy(linked = true, lastAlive = System.currentTimeMillis()) }

    // --- what the pages report ----------------------------------------------------------------------------------

    private fun onEvent(session: WaSession, msg: JSONObject) {
        val account = app.accounts.list.value.firstOrNull { it.id == session.account } ?: return
        when (msg.optString("event")) {
            "state" -> {
                // A page that loads anew plays nothing, whatever it was playing.
                app.sound.stop(session.account)
                if (session.state.value != PageState.READY) calling(session, null)
                if (isUnlocked(account)) note("page: ${session.state.value}")
                when (session.state.value) {
                    PageState.READY -> {
                        alive(account.id)
                        app.scope.launch { catchUp(account.id) }
                    }
                    PageState.LIMITED -> alive(account.id)
                    PageState.LOGIN -> if (account.linked) {
                        app.accounts.update(account.id) { it.copy(linked = false) }
                        app.notifier.clear(account.id)
                    }
                    else -> Unit
                }
            }
            "message" -> arrived(Incoming.of(account.id, msg))
            // Kept back by the page itself: muted, old, in a locked chat, or its sign-in is still settling.
            "quiet" -> if (isUnlocked(account)) note("message: ${msg.optString("why")}")
            "trimmed" -> note(if (msg.has("error")) "old messages not cleared: ${msg.optString("error")}" else "old messages cleared: ${msg.optInt("gone")}, ${msg.optInt("kept")} kept, ${msg.optInt("index")} from the index, ${msg.optLong("ms") / 1000} s")
            "voice" -> app.sound.voice(session.account, msg)
            "call" -> calling(session, msg.optString("state").takeIf { it == "calling" || it == "talking" }?.let { Call(account.id, msg.optString("name"), it == "talking") })
            "me" -> app.faces.update(account.id, msg.optString("picture"))
            "picture" -> if (isUnlocked(account)) app.notifier.picture(account.id, msg.optString("chat"), msg.optString("picture"))
            "read" -> app.notifier.clear(account.id, msg.optString("chat"))
        }
    }

    private fun calling(session: WaSession, now: Call?) {
        if (now == null && _call.value?.account != session.account) return
        session.calling = now != null
        _call.value = now
        // Also for a call started on WhatsApp's own page: it goes on when the driver leaves the app.
        if (now != null) CallService.start(app)
    }

    /** Only while a signed-in page cannot be listened to, and only with one open: a web notification names no account. */
    private fun webNotification(title: String, text: String) {
        val session = sessions.value.values.singleOrNull()?.takeIf { it.state.value == PageState.LIMITED } ?: return
        val account = unlocked().firstOrNull { it.id == session.account } ?: return
        app.notifier.show(Incoming(account.id, chat = "", name = title, sender = title, group = false, type = "chat", text = text, time = System.currentTimeMillis()))
    }

    // --- what the rest of the app, and other apps, may ask -------------------------------------------------------

    /**
     * Runs one of the page's commands for an unlocked account: [account] when given, else the one the chat last wrote
     * to, else the first. Waits for a page that is still opening. Throws [WaException] "locked" when no such account's phone is connected.
     */
    suspend fun ask(cmd: String, args: JSONObject, account: String? = null): JSONObject {
        val id = account ?: app.notifier.accountOf(args.optString("chat"))
        val open = unlocked().filter { id == null || it.id == id }
        if (open.isEmpty()) throw WaException("locked")
        val pages = open.mapNotNull { sessions.value[it.id] }
        val ready = { pages.firstOrNull { it.state.value == PageState.READY } }
        if (ready() == null && pages.any { it.state.value == PageState.LOADING }) withTimeoutOrNull(OPENING_MS) {
            combine(pages.map { it.state }) { }.first { ready() != null || pages.none { it.state.value == PageState.LOADING } }
        }
        val session = ready() ?: throw WaException(if (pages.any { it.state.value == PageState.LOGIN }) "not_linked" else "not_ready")
        if (cmd == "call") {
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) throw WaException("no_microphone")
            session.calling = true
        }
        val result = try {
            session.ask(cmd, args)
        } catch (e: WaException) {
            if (cmd == "call") session.calling = _call.value?.account == session.account
            throw e
        }
        // Sent is sent, but nothing is read out once the phone has left while the page was answering.
        if (cmd != "send" && unlocked().none { it.id == session.account }) throw WaException("locked")
        if (cmd == "send" || cmd == "read" || cmd == "mute") app.notifier.clear(session.account, args.optString("chat"))
        return result.put("account", session.account)
    }

    /** Ends the call. Not behind the lock: a call whose phone has left must still end. A page that does not manage is loaded anew, which ends it too. */
    suspend fun hangUp() {
        val session = sessions.value[_call.value?.account ?: return] ?: return
        try {
            session.ask("hangup")
        } catch (e: WaException) {
            session.restart("did not hang up")
        }
    }

    /** Sends to a person by name or number: {sent: true}, or {sent: false} and the people it could be. */
    suspend fun sendTo(to: String, text: String): JSONObject {
        val found = ask("find", JSONObject().put("to", to))
        val people = found.optJSONArray("found") ?: JSONArray()
        return when (people.length()) {
            0 -> throw WaException("nobody")
            1 -> ask("send", JSONObject().put("chat", people.getJSONObject(0).getString("id")).put("text", text), found.getString("account")).put("sent", true)
            else -> found.put("sent", false)
        }
    }

    private companion object {
        const val TAG = "WaHub"
        const val CLOSE_DELAY_MS = 60_000L
        val FIRST_CHECK_MS = if (BuildConfig.DEBUG) 5_000L else 60_000L
        val CHECK_MS = if (BuildConfig.DEBUG) 15_000L else 60_000L
        const val STUCK_CHECKS = 5
        const val REFRESH_WAIT_MS = 3 * 60_000L
        val REFRESH_STAY_MS = if (BuildConfig.DEBUG) 5_000L else 60_000L
        const val TIDY_WAIT_MS = 20 * 60_000L
        const val OPENING_MS = 40_000L
        const val KEEP_ALIVE_RETRY_MS = 60 * 60_000L
        const val SPARE_FRESH_MS = 90_000L // WhatsApp's own page asks for a tap to show a new code after about two minutes
        const val TRAIL = 8
    }
}
