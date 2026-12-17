package com.carlosrpg.whatsappauto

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

/**
 * Who may use what: opens the page of every account whose phone is connected, keeps the others shut except for a
 * short sign-in refresh now and then, and lets messages out only for connected ones. Everything that shows, reads or
 * sends a message goes through [unlocked], so there is one lock. Main thread only.
 */
class Hub(private val app: App) {
    private val _sessions = MutableStateFlow<Map<String, WaSession>>(emptyMap())
    val sessions: StateFlow<Map<String, WaSession>> = _sessions.asStateFlow()

    /** What is on screen, as account to chat, the chat empty for the list. What shows there needs no notification. */
    var onScreen: Pair<String, String>? = null

    /** The app's screen is open. Told by the activity itself: its drawing code, which sets [onScreen], stops with the screen. */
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
    private var refreshing: String? = null
    private val closing = HashMap<String, Job>()
    /** The accounts unlocked at the last look. */
    private var here = emptySet<String>()
    /** For how many checks in a row a page has been loading. */
    private val loading = HashMap<String, Int>()

    fun start() {
        Engine.onWebNotification = ::webNotification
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

    /** The accounts whose phone is connected right now. */
    fun unlocked(): List<Account> = app.accounts.list.value.filter(::isUnlocked)

    private fun reconcile() {
        val accounts = app.accounts.list.value
        val before = here
        here = unlocked().map { it.id }.toSet()
        here.forEach { id ->
            closing.remove(id)?.cancel()
            app.accounts.update(id) { it.here(System.currentTimeMillis()) }
            openPage(id)
            // Its link blinked: its notifications went with it, and the page, still open, will not tell again by itself.
            if (id !in before) app.scope.launch { catchUp(id) }
        }
        // Its gap counts from when it left, not from the last check.
        (before - here).forEach { id -> app.accounts.update(id) { it.copy(hereLast = System.currentTimeMillis()) } }
        for (id in sessions.value.keys - here) {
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
        val found = try {
            session.ask("unread", JSONObject().put("since", (account.hereSince - CLOCK_SLACK_MS) / 1000)).getJSONArray("messages")
        } catch (e: WaException) {
            return e.message != "no_answer"
        }
        for (i in 0 until found.length()) arrived(Incoming.of(id, found.getJSONObject(i)))
        return true
    }

    private fun arrived(message: Incoming) {
        val account = unlocked().firstOrNull { it.id == message.account } ?: return
        // A page syncing after the phone paired, or kept open a moment after it left, also reports what came while away.
        if (!account.cameWhileHere(message.time)) return
        val seen = visible && onScreen?.let { (id, chat) -> id == message.account && (chat.isEmpty() || chat == message.chat) } == true
        if (seen) app.notifier.seen(message) else app.notifier.show(message)
    }

    private suspend fun keepAlive() {
        unlocked().forEach { account -> app.accounts.update(account.id) { it.here(System.currentTimeMillis()) } }
        // Open pages hold their own connection; asked something so one that hangs is noticed and loaded again.
        sessions.value.values.toList().forEach { session ->
            val id = session.account
            when (session.state.value) {
                PageState.READY -> if (catchUp(id)) alive(id) else session.restart()
                PageState.LOADING -> {
                    loading[id] = (loading[id] ?: 0) + 1
                    if (loading[id] == STUCK_CHECKS) session.restart()
                    if (loading[id]!! < STUCK_CHECKS) return@forEach
                }
                else -> Unit
            }
            loading.remove(id)
        }
        while (true) {
            val due = keepAliveDue(app.accounts.list.value, app.bluetooth.connected.value.map { it.address }.toSet(), System.currentTimeMillis()) ?: return
            refresh(due)
        }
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

    private fun alive(id: String) = app.accounts.update(id) { it.copy(linked = true, lastAlive = System.currentTimeMillis()) }

    // --- what the pages report ----------------------------------------------------------------------------------

    private fun onEvent(session: WaSession, msg: JSONObject) {
        val account = app.accounts.list.value.firstOrNull { it.id == session.account } ?: return
        when (msg.optString("event")) {
            "state" -> when (session.state.value) {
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
            "message" -> arrived(Incoming.of(account.id, msg))
            "me" -> app.faces.update(account.id, msg.optString("picture"))
            "picture" -> if (isUnlocked(account)) app.notifier.picture(account.id, msg.optString("chat"), msg.optString("picture"))
            "read" -> app.notifier.clear(account.id, msg.optString("chat"))
        }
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
        val result = session.ask(cmd, args)
        // Sent is sent, but nothing is read out once the phone has left while the page was answering.
        if (cmd != "send" && unlocked().none { it.id == session.account }) throw WaException("locked")
        if (cmd == "send" || cmd == "read") app.notifier.clear(session.account, args.optString("chat"))
        return result.put("account", session.account)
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
        const val OPENING_MS = 40_000L
        const val KEEP_ALIVE_RETRY_MS = 60 * 60_000L
    }
}
