package com.carlosrpg.whatsappauto

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLDecoder

/** What another app asked to send: [to] a name or a number, null when it named nobody. */
data class SendRequest(val to: String?, val text: String?)

/** Reads the forms assistants use: the app's own extras, smsto:, whatsapp://send, wa.me and api.whatsapp.com links. */
internal fun parseSend(data: String?, to: String?, text: String?): SendRequest {
    val address = data?.substringBefore('?').orEmpty()
    val query = data?.substringAfter('?', "").orEmpty().substringBefore('#').split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to decoded(it.substringAfter('=')) }
    val number = when {
        address.startsWith("sms") -> decoded(address.substringAfter(':')).trimStart('/')
        "wa.me/" in address -> address.substringAfter("wa.me/").trim('/')
        else -> query["phone"]
    }
    fun String?.given() = this?.trim()?.ifEmpty { null }
    return SendRequest(to.given() ?: number.given(), text.given() ?: (query["text"] ?: query["body"]).given())
}

private fun decoded(s: String) = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

/**
 * Sends a message for another app (an AI assistant, mostly), over whatever is on screen: finds the person, takes the
 * text by voice when none came, and sends only once the driver has pressed Send, since any app can start this. The
 * caller gets RESULT_OK when the message went out.
 */
open class SendActivity : ComponentActivity() {
    protected sealed interface Step {
        data object Working : Step
        data class Choose(val people: List<Pair<String, String>>) : Step
        data object Listening : Step
        data object Confirm : Step
        data object Sent : Step
        data class Failed(val text: String) : Step
    }

    private var step by mutableStateOf<Step>(Step.Working)
    private var text by mutableStateOf("")
    private var name by mutableStateOf("")
    private var chat = ""
    private var account: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val request = parseSend(intent.dataString, intent.getStringExtra("to"), intent.getStringExtra("text") ?: intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getStringExtra("sms_body"))
        text = request.text?.take(MAX_TEXT).orEmpty()
        start { resolve(request.to) }
        setContent {
            // Whose account it is may leave while this is up.
            val here by app.bluetooth.connected.collectAsState()
            LaunchedEffect(here) { if (app.hub.unlocked().isEmpty()) step = Step.Failed(getString(R.string.error_locked)) }
            Card()
        }
    }

    private fun start(block: suspend () -> Unit) = lifecycleScope.launch {
        try {
            block()
        } catch (e: WaException) {
            step = Step.Failed(MainActivity.errorText(this@SendActivity, e))
        }
    }

    /** Who it goes to. Nobody named: the most recent chats to pick from; [ReplyActivity] knows better. */
    protected open suspend fun resolve(to: String?) {
        val answer = if (to != null) app.hub.ask("find", JSONObject().put("to", to)) else app.hub.ask("chats", JSONObject().put("limit", 6))
        val list = answer.getJSONArray(if (to != null) "found" else "chats")
        val people = (0 until list.length()).map(list::getJSONObject).map { it.getString("id") to it.getString("name") }
        account = answer.getString("account")
        when {
            people.isEmpty() -> throw WaException("nobody")
            people.size == 1 && to != null -> picked(people[0].first, people[0].second, account)
            else -> step = Step.Choose(people)
        }
    }

    protected suspend fun picked(id: String, who: String, from: String?) {
        chat = id
        name = who
        account = from
        if (text.isNotEmpty()) step = Step.Confirm else listen()
    }

    private suspend fun listen() {
        step = Step.Listening
        text = Dictation.listen(this)?.take(MAX_TEXT) ?: throw WaException("nothing_heard")
        step = Step.Confirm
    }

    private suspend fun send() {
        step = Step.Working
        app.hub.ask("send", JSONObject().put("chat", chat).put("text", text), account)
        setResult(RESULT_OK, Intent().putExtra("name", name))
        step = Step.Sent
        delay(SENT_MS)
        finish()
    }

    @Composable
    private fun Card() = Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickable(quiet(), null) { finish() }.systemBarsPadding().padding(24.dp), Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 860.dp).fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(Ui.Background).clickable(quiet(), null) { }.padding(28.dp),
            Arrangement.spacedBy(20.dp),
        ) {
            val now = step
            if (name.isNotEmpty() && now !is Step.Choose) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(18.dp), Alignment.CenterVertically) {
                Face(name, 64.dp)
                Label(name, 28.sp, weight = FontWeight.Bold, lines = 1)
            }
            when (now) {
                Step.Working -> Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(64.dp), Ui.Green, strokeWidth = 6.dp) }
                is Step.Choose -> {
                    Label(stringResource(R.string.send_who), 28.sp, weight = FontWeight.Bold)
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                        now.people.forEach { (id, who) -> Tile(who, onClick = { start { picked(id, who, account) } }, leading = { Face(who) }) }
                    }
                }
                Step.Listening -> BigButton(stringResource(R.string.listening), Modifier.fillMaxWidth(), Icons.Mic, pulse = true) { }
                Step.Confirm -> {
                    Label(
                        text, 26.sp, lines = 8,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0xFF0F3D2C)).padding(22.dp),
                    )
                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
                        RoundButton(Icons.Mic, stringResource(R.string.speak_again)) { start { listen() } }
                        BigButton(stringResource(R.string.send), Modifier.weight(1f), Icons.Send) { start { send() } }
                    }
                }
                Step.Sent -> Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    Icon(Icons.Check, Ui.Green, 44.dp)
                    Label(stringResource(R.string.sent), 26.sp, Ui.Green, FontWeight.SemiBold)
                }
                is Step.Failed -> Label(now.text, 24.sp, Ui.Amber)
            }
            if (now != Step.Sent) BigButton(stringResource(if (now is Step.Failed) R.string.close else R.string.cancel), Modifier.fillMaxWidth(), primary = false) { finish() }
        }
    }

    /** A click that shows no ripple: the dimmed surround, and the card that keeps touches off it. */
    @Composable
    private fun quiet() = androidx.compose.runtime.remember { MutableInteractionSource() }

    private companion object {
        const val MAX_TEXT = 2_000
        const val SENT_MS = 1_200L
    }
}

/** The same, for an answer: with nobody named it goes to whoever wrote last. */
class ReplyActivity : SendActivity() {
    override suspend fun resolve(to: String?) {
        val last = if (to == null) app.notifier.latest() else null
        if (last != null) picked(last.chat, last.name, last.account) else super.resolve(to)
    }
}
