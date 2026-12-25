package com.carlosrpg.whatsappauto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.mozilla.geckoview.GeckoView
import kotlin.math.abs

/**
 * The app's one screen. What it shows follows from whose phone is connected: no account yet, the setup; none of the
 * accounts' phones here, the lock; otherwise that person's WhatsApp, until their phone leaves.
 */
class MainActivity : ComponentActivity() {
    /** The account on show; another unlocked one can be picked from the accounts page. */
    private var chosen by mutableStateOf<String?>(null)
    private var page by mutableStateOf(Page.CHAT)
    private var onShow by mutableStateOf(false)
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private enum class Page { CHAT, ACCOUNTS, ADD }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The window is laid out here, bars and keyboard included: only then is the app told that the keyboard is up.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        if (savedInstanceState == null) handle(intent)
        setContent { Box(Modifier.fillMaxSize().background(Ui.Background).systemBarsPadding().imePadding()) { Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        app.bluetooth.refresh()
        onShow = true
    }

    // In front, not merely started: under the car's own panels, or a dialog, nobody is reading it.
    override fun onResume() {
        super.onResume()
        app.hub.visible = true
    }

    override fun onPause() {
        super.onPause()
        app.hub.visible = false
    }

    override fun onStop() {
        super.onStop()
        onShow = false
    }

    /** A notification's conversation, or a person named by another app. Only ever opens what is unlocked. */
    private fun handle(intent: Intent) {
        // The assistant was asked for a call, and this app has no microphone yet: only a screen can ask for it.
        if (intent.hasExtra("microphone")) askMic.launch(Manifest.permission.RECORD_AUDIO)
        // An app that was told not_allowed brings the driver to where it can be let in.
        if (intent.hasExtra("access")) page = Page.ACCOUNTS
        val account = intent.getStringExtra(ACCOUNT)
        val chat = intent.getStringExtra(CHAT)
        val to = intent.getStringExtra("to")
        if (chat == null && to == null) return
        page = Page.CHAT
        account?.let { chosen = it }
        app.scope.launch {
            try {
                val target = if (chat != null) JSONObject().put("id", chat) else {
                    val found = app.hub.ask("find", JSONObject().put("to", to)).getJSONArray("found")
                    if (found.length() == 0) throw WaException("nobody")
                    found.getJSONObject(0)
                }
                val opened = app.hub.ask("open", JSONObject().put("chat", target.getString("id")), account)
                chosen = opened.getString("account")
            } catch (e: WaException) {
                Toast.makeText(this@MainActivity, errorText(this@MainActivity, e), Toast.LENGTH_LONG).show()
            }
        }
    }

    @Composable
    private fun Screen() {
        val accounts by app.accounts.list.collectAsState()
        val here by app.bluetooth.connected.collectAsState()
        val sessions by app.hub.sessions.collectAsState()
        val open = accounts.filter { a -> here.any { it.address == a.device } }
        val account = open.firstOrNull { it.id == chosen } ?: open.firstOrNull()
        val session = account?.let { sessions[it.id] }
        when {
            accounts.isEmpty() -> AddPage(here, first = true)
            page == Page.ADD -> AddPage(here, first = false)
            page == Page.ACCOUNTS -> AccountsPage(accounts, here, account)
            account == null -> LockedPage(accounts)
            session != null -> ChatPage(account, session)
        }
    }

    // --- setup ---------------------------------------------------------------------------------------------------

    @Composable
    private fun AddPage(here: List<PairedDevice>, first: Boolean) = Page {
        if (!first) BackHandler { page = Page.ACCOUNTS }
        // WhatsApp loads behind this page, so its code is up when the person is done here.
        DisposableEffect(Unit) {
            app.hub.prepare()
            onDispose { app.hub.unprepare() }
        }
        var device by remember { mutableStateOf<PairedDevice?>(null) }
        var name by remember { mutableStateOf("") }
        // A phone that has left cannot be tied to.
        val picked = here.firstOrNull { it == device } ?: here.singleOrNull()
        LaunchedEffect(picked) { name = picked?.let { personOf(it.name) }.orEmpty() }
        Emblem(Icons.Lock)
        Label(stringResource(if (first) R.string.setup_title else R.string.add_title), 34.sp, weight = FontWeight.Bold, align = TextAlign.Center)
        Label(stringResource(R.string.setup_text), 20.sp, Ui.Soft, align = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        if (here.isEmpty()) {
            Tile(stringResource(R.string.setup_no_phone), stringResource(R.string.setup_no_phone_hint), leading = { Icon(Icons.Bluetooth, Ui.Amber, 40.dp) })
            BigButton(stringResource(R.string.bluetooth_settings), Modifier.fillMaxWidth(), Icons.Bluetooth, primary = false) {
                runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            }
        } else {
            Label(stringResource(R.string.setup_which_phone), 22.sp, weight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth())
            here.forEach { d ->
                Tile(d.name, stringResource(R.string.connected_now), selected = d == picked, onClick = { device = d }, leading = { Icon(Icons.Bluetooth, if (d == picked) Ui.Green else Ui.Muted, 40.dp) }) {
                    if (d == picked) Icon(Icons.Check, Ui.Green)
                }
            }
            Label(stringResource(R.string.setup_name), 22.sp, weight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth())
            BasicTextField(
                name, { name = it.take(40) }, Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Ui.Surface).border(1.dp, Ui.Hairline, RoundedCornerShape(24.dp)).padding(24.dp),
                textStyle = TextStyle(Ui.Text, 24.sp), singleLine = true, cursorBrush = SolidColor(Ui.Green),
            )
            BigButton(stringResource(R.string.setup_continue), Modifier.fillMaxWidth(), enabled = picked != null && name.isNotBlank()) {
                val phone = picked ?: return@BigButton
                val account = Account(app.accounts.nextId(), name.trim(), phone.address, phone.name)
                app.accounts.add(account)
                chosen = account.id
                page = Page.CHAT
            }
        }
        if (!first) BigButton(stringResource(R.string.cancel), Modifier.fillMaxWidth(), primary = false) { page = Page.ACCOUNTS }
    }

    // --- locked --------------------------------------------------------------------------------------------------

    @Composable
    private fun LockedPage(accounts: List<Account>) = Page {
        Emblem(Icons.Lock)
        Label(stringResource(R.string.locked_title), 34.sp, weight = FontWeight.Bold, align = TextAlign.Center)
        Label(stringResource(R.string.locked_text), 20.sp, Ui.Soft, align = TextAlign.Center)
        accounts.map { it.deviceName }.distinct().forEach { Tile(it, stringResource(R.string.not_connected), leading = { Icon(Icons.Bluetooth, Ui.Muted, 40.dp) }) }
        BigButton(stringResource(R.string.accounts), Modifier.fillMaxWidth(), primary = false) { page = Page.ACCOUNTS }
    }

    // --- accounts ------------------------------------------------------------------------------------------------

    @Composable
    private fun AccountsPage(accounts: List<Account>, here: List<PairedDevice>, current: Account?) = Page {
        BackHandler { page = Page.CHAT }
        var removing by remember { mutableStateOf<String?>(null) }
        val sessions by app.hub.sessions.collectAsState()
        val faces by app.faces.all.collectAsState()
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
            RoundButton(Icons.Back, stringResource(R.string.back)) { page = Page.CHAT }
            Label(stringResource(R.string.accounts), 32.sp, weight = FontWeight.Bold)
        }
        accounts.forEach { a ->
            val unlocked = here.any { it.address == a.device }
            // Of a locked account only the phone's name shows, which the car's own Bluetooth list shows as well.
            Tile(
                if (unlocked) a.name else stringResource(R.string.locked_account),
                when {
                    !unlocked -> stringResource(R.string.connect_to_open, a.deviceName)
                    !a.linked -> stringResource(R.string.not_linked)
                    else -> stringResource(R.string.last_checked, DateUtils.getRelativeTimeSpanString(a.lastAlive).toString())
                },
                selected = a.id == current?.id,
                onClick = if (unlocked) ({ chosen = a.id; page = Page.CHAT }) else null,
                leading = { if (unlocked) Face(a.name, picture = faces[a.id]) else Box(Modifier.size(56.dp), Alignment.Center) { Icon(Icons.Lock, Ui.Muted, 36.dp) } },
            ) { RoundButton(Icons.Trash, stringResource(R.string.remove), Ui.Red) { removing = if (removing == a.id) null else a.id } }
            if (removing == a.id) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
                BigButton(stringResource(R.string.cancel), Modifier.weight(1f), primary = false) { removing = null }
                BigButton(stringResource(R.string.remove_yes), Modifier.weight(1f), color = Ui.Red) { removing = null; app.hub.remove(a) }
            }
        }
        BigButton(stringResource(R.string.add_title), Modifier.fillMaxWidth(), Icons.Plus, primary = false) { page = Page.ADD }
        val car by app.accounts.carLayout.collectAsState()
        Tile(stringResource(R.string.car_layout), stringResource(R.string.car_layout_hint), onClick = { app.accounts.setCarLayout(!car) }) {
            Label(stringResource(if (car) R.string.on else R.string.off), 22.sp, if (car) Ui.Green else Ui.Muted, FontWeight.Bold)
        }
        val guests by app.access.guests.collectAsState()
        var letting by remember { mutableStateOf<String?>(null) }
        guests.forEach { g ->
            // Anyone may shut an app out; only someone whose messages these are lets it in.
            Tile(
                g.label, stringResource(if (g.allowed) R.string.access_on else R.string.access_off, g.app),
                onClick = if (g.allowed) ({ app.access.set(g.app, false) }) else if (current != null) ({ letting = if (letting == g.app) null else g.app }) else null,
            ) { Label(stringResource(if (g.allowed) R.string.on else R.string.off), 22.sp, if (g.allowed) Ui.Green else Ui.Amber, FontWeight.Bold) }
            if (letting == g.app && current != null) {
                Label(stringResource(R.string.access_ask, g.label), 20.sp, Ui.Amber, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
                    BigButton(stringResource(R.string.cancel), Modifier.weight(1f), primary = false) { letting = null }
                    BigButton(stringResource(R.string.access_allow), Modifier.weight(1f)) { letting = null; app.access.set(g.app, true) }
                }
            }
        }
        val used by app.storage.used.collectAsState()
        val clearing by app.storage.clearing.collectAsState()
        var asking by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { app.storage.measure() }
        Tile(stringResource(R.string.storage), stringResource(if (clearing) R.string.storage_clearing else R.string.storage_hint)) {
            used?.let { Label(Formatter.formatShortFileSize(this@MainActivity, it), 22.sp, Ui.Soft, FontWeight.Bold) }
            if (clearing) CircularProgressIndicator(Modifier.size(40.dp), Ui.Green)
            // The page itself does the clearing, and is only open while its phone is here.
            else if (current != null) RoundButton(Icons.Trash, stringResource(R.string.storage_clear), Ui.Red) { asking = !asking }
        }
        if (asking && !clearing) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
            BigButton(stringResource(R.string.cancel), Modifier.weight(1f), primary = false) { asking = false }
            BigButton(stringResource(R.string.storage_clear), Modifier.weight(1f), color = Ui.Red) { asking = false; app.storage.clear() }
        }
        val blocked = remember(onShow) { app.notifier.blocked() }
        Tile(stringResource(R.string.notify_title), blocked ?: stringResource(R.string.notify_ok), onClick = if (blocked == null && current != null) ({ app.notifier.test(current.id) }) else null) {
            Label(stringResource(if (blocked == null) R.string.on else R.string.off), 22.sp, if (blocked == null) Ui.Green else Ui.Amber, FontWeight.Bold)
        }
        // For when a message did not arrive: where the page is, and what became of the last ones. Not a word of them.
        sessions.values.firstOrNull { it.account == current?.id }?.let { s ->
            val state by s.state.collectAsState()
            val trail by app.hub.trail.collectAsState()
            val clock = if (abs(s.clockAhead) > CLOCK_SLACK_MS / 1000) " · car clock ${s.clockAhead} s ahead" else ""
            val status = "WhatsApp: $state" + (if (s.missing.isEmpty()) "" else " · ${s.missing}") + clock
            Label((listOf(status) + trail).joinToString("\n"), 16.sp, Ui.Muted, modifier = Modifier.fillMaxWidth())
        }
    }

    private fun quickSettingsHere() = packageManager.resolveContentProvider("com.carlosrpg.cherry.quicksettings.voice", 0) != null

    // --- WhatsApp ------------------------------------------------------------------------------------------------

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun ChatPage(account: Account, session: WaSession) {
        val state by session.state.collectAsState()
        val view by session.view.collectAsState()
        BackHandler { if (view.inChat || view.panel) session.post("back") else moveTaskToBack(true) }
        DisposableEffect(account.id, view) {
            app.hub.onScreen = account.id to view.chat
            onDispose { app.hub.onScreen = null }
        }
        val blocked = remember(onShow) { app.notifier.blocked() }
        Column(Modifier.fillMaxSize()) {
            if (state == PageState.LOGIN) LinkHelp(account)
            if (state == PageState.LIMITED) LimitedNotice()
            // Said where it is seen: without it the app looks fine and announces nothing.
            if (blocked != null && !view.inChat) Label(blocked, 18.sp, Ui.Amber, modifier = Modifier.fillMaxWidth().background(Ui.Surface).padding(horizontal = 28.dp, vertical = 14.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // Kept while the app is off screen: one made anew on the way back got no surface and stayed white. That nobody
                // is looking, so that messages are announced, the page is told by the hub (see Hub.visible).
                AndroidView(
                    factory = { GeckoView(it) },
                    modifier = Modifier.fillMaxSize(),
                    update = { if (it.session !== session.gecko) { it.releaseSession(); it.setSession(session.gecko) }; app.hub.showing = session },
                    onRelease = { it.releaseSession(); app.hub.showing = null },
                )
                if (state == PageState.LOADING || state == PageState.OFFLINE) Column(
                    Modifier.fillMaxSize().background(Ui.Background), Arrangement.spacedBy(24.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
                ) {
                    if (state == PageState.OFFLINE) Emblem(Icons.Offline, Ui.Amber) else CircularProgressIndicator(Modifier.size(72.dp), Ui.Green, strokeWidth = 6.dp)
                    Label(stringResource(if (state == PageState.OFFLINE) R.string.offline else R.string.opening), 24.sp, Ui.Soft)
                }
                // Outside a conversation there is nothing to speak or send: no bar, only the way to the accounts.
                if (!view.inChat && !WindowInsets.isImeVisible) Box(Modifier.align(Alignment.BottomEnd).padding(20.dp)) { Me(account) }
            }
            // While typing, the keyboard takes the bar's place: the conversation gets that room. Its state is kept.
            if (view.inChat) Box(if (WindowInsets.isImeVisible) Modifier.height(0.dp) else Modifier) { Dock(account, session, state, view) }
        }
    }

    /** Over WhatsApp's own QR code page: what to do with it. */
    @Composable
    private fun LinkHelp(account: Account) = Row(
        Modifier.fillMaxWidth().background(Ui.Surface).padding(horizontal = 28.dp, vertical = 20.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically,
    ) {
        Face(account.name, 64.dp)
        Column {
            Label(stringResource(R.string.link_title, account.name), 24.sp, weight = FontWeight.Bold)
            Label(stringResource(R.string.link_steps), 19.sp, Ui.Soft)
        }
    }

    /** Shown only once it has lasted: the page is in this state for a moment on every start. */
    @Composable
    private fun LimitedNotice() {
        var late by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(LIMITED_GRACE_MS); late = true }
        if (late) Label(stringResource(R.string.limited), 18.sp, Ui.Amber, modifier = Modifier.fillMaxWidth().background(Ui.Surface).padding(horizontal = 28.dp, vertical = 14.dp))
    }

    /** Whose WhatsApp this is; a tap opens the accounts. */
    @Composable
    private fun Me(account: Account) {
        val faces by app.faces.all.collectAsState()
        val label = stringResource(R.string.accounts)
        Box(
            Modifier.size(Ui.Touch).clip(CircleShape).background(Ui.Surface).clickable(role = Role.Button) { page = Page.ACCOUNTS }.semantics { contentDescription = label },
            Alignment.Center,
        ) { Face(account.name, 74.dp, faces[account.id]) }
    }

    /** The bar under a conversation, at the hand's reach: back, speak, send. */
    @Composable
    private fun Dock(account: Account, session: WaSession, state: PageState, view: PageView) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var listening by remember { mutableStateOf<Job?>(null) }
        var draft by remember { mutableStateOf(false) }
        var said by remember { mutableStateOf<String?>(null) }
        // Another conversation, another draft.
        LaunchedEffect(view) { draft = false; said = null }
        LaunchedEffect(said) { if (said != null && !draft) { delay(MESSAGE_MS); said = null } }
        fun run(block: suspend () -> Unit) = scope.launch {
            try {
                block()
            } catch (e: WaException) {
                said = errorText(context, e)
            }
        }
        fun speak() {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED && !quickSettingsHere()) {
                return askMic.launch(Manifest.permission.RECORD_AUDIO)
            }
            said = null
            listening = run {
                try {
                    val text = Dictation.listen(context) ?: throw WaException("nothing_heard")
                    session.ask("insert", JSONObject().put("text", if (draft) " $text" else text))
                    draft = true
                } finally {
                    listening = null
                }
            }
        }
        Column(Modifier.fillMaxWidth().background(Ui.Surface).padding(horizontal = 20.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
            said?.let { Label(it, 18.sp, Ui.Amber, modifier = Modifier.padding(horizontal = 12.dp)) }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                val ready = state == PageState.READY || state == PageState.LIMITED
                RoundButton(Icons.Back, stringResource(R.string.back)) { session.post("back") }
                when {
                    listening != null -> BigButton(stringResource(R.string.listening), Modifier.weight(1f), Icons.Mic, pulse = true) { listening?.cancel() }
                    draft -> {
                        RoundButton(Icons.Close, stringResource(R.string.discard), Ui.Red) { draft = false; session.post("clearDraft") }
                        RoundButton(Icons.Mic, stringResource(R.string.speak_more)) { speak() }
                        BigButton(stringResource(R.string.send), Modifier.weight(1f), Icons.Send) { run { session.ask("sendDraft"); draft = false } }
                    }
                    else -> BigButton(stringResource(R.string.speak_message), Modifier.weight(1f), Icons.Mic, enabled = ready) { speak() }
                }
                Me(account)
            }
        }
    }

    companion object {
        private const val ACCOUNT = "account"
        private const val CHAT = "chat"
        private const val MESSAGE_MS = 6_000L
        private const val LIMITED_GRACE_MS = 30_000L

        fun open(context: Context, account: String, chat: String): Intent =
            Intent(context, MainActivity::class.java).setData(Uri.fromParts("wa", "$account/$chat", null)).putExtra(ACCOUNT, account).putExtra(CHAT, chat)

        /** "Ana's iPhone", "iPhone de Ana" -> "Ana"; anything else as it is. */
        internal fun personOf(device: String): String =
            Regex("^(.+?)['’]s\\s").find(device)?.groupValues?.get(1) ?: Regex("\\s(?:de|do|da)\\s(.+)$").find(device)?.groupValues?.get(1) ?: device

        fun errorText(context: Context, e: WaException): String = context.getString(
            when (e.message) {
                "locked" -> R.string.error_locked
                "not_linked" -> R.string.error_not_linked
                "not_ready", "no_answer" -> R.string.error_not_ready
                "nobody", "no_chat" -> R.string.error_nobody
                "no_voice" -> R.string.error_no_voice
                "nothing_heard" -> R.string.error_nothing_heard
                else -> R.string.error_other
            }
        )
    }
}
