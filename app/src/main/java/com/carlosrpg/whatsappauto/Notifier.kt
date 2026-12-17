package com.carlosrpg.whatsappauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One message received. [chat] is WhatsApp's id of the conversation, empty when only its title is known. */
data class Incoming(
    val account: String, val chat: String, val name: String, val sender: String, val group: Boolean,
    val type: String, val text: String, val time: Long,
    /** WhatsApp's id of the message; empty when it came without one. */
    val id: String = "",
) {
    val key get() = chat.ifEmpty { name }

    companion object {
        fun of(account: String, m: JSONObject) = Incoming(
            account, m.optString("chat"), m.optString("name"), m.optString("sender"), m.optBoolean("group"), m.optString("type"),
            m.optString("text"), m.optLong("time") * 1000, m.optString("id"),
        )
    }
}

/**
 * The messages as Android message notifications, one per conversation, in the form Android Auto asks of messaging
 * apps: a conversation style, a reply action that takes text, a mark-as-read action. The car's own screen does not
 * show them; QuickSettings reads them from here and does. Main thread only.
 */
class Notifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    /** The unread messages shown, by account and conversation. */
    private val shown = LinkedHashMap<Pair<String, String>, List<Incoming>>()
    private val pictures = HashMap<Pair<String, String>, Bitmap>()
    /** The ids of unread messages that were seen on screen or swiped away: not announced again. */
    private val passed = HashSet<String>()

    init {
        manager.createNotificationChannel(NotificationChannel(MESSAGES, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel(SERVICE, context.getString(R.string.channel_service), NotificationManager.IMPORTANCE_MIN))
        // Left from a process that was killed: whose phone is here now is not known yet.
        manager.activeNotifications.filter { it.tag != null }.forEach { manager.cancel(it.tag, MESSAGE_ID) }
    }

    /** The account [chat] last wrote to, while its message is still unread. */
    fun accountOf(chat: String): String? = if (chat.isEmpty()) null else shown.keys.lastOrNull { it.second == chat }?.first

    /** The newest unread message: what "reply" means with nobody named. */
    fun latest(): Incoming? = shown.values.mapNotNull { it.lastOrNull() }.filter { it.chat.isNotEmpty() }.maxByOrNull { it.time }

    fun show(message: Incoming) {
        val key = message.account to message.key
        val before = shown[key].orEmpty()
        if (message.id.isNotEmpty() && (message.id in passed || before.any { it.id == message.id })) return
        val lines = (before + message).sortedBy { it.time }.takeLast(MAX_LINES)
        if (lines == before) return
        shown[key] = lines
        post(key, alert = true)
    }

    /** [message] was on screen as it arrived. */
    fun seen(message: Incoming) {
        passed += message.id
    }

    /** The driver swiped the conversation's notification away: only what comes after it is news. */
    fun dismissed(account: String, chat: String) {
        shown.remove(account to chat)?.forEach { passed += it.id }
    }

    /** The conversation's profile picture, at [url]: it comes after the message, which does not wait for it. */
    fun picture(account: String, chat: String, url: String) {
        val key = account to chat
        context.app.scope.launch {
            pictures[key] = withContext(Dispatchers.IO) { runCatching { Faces.download(url) }.getOrNull() } ?: return@launch
            // Still unread, and not locked meanwhile.
            if (key in shown) post(key, alert = false)
        }
    }

    fun clear(account: String, chat: String? = null) {
        shown.keys.filter { it.first == account && (chat == null || it.second == chat) }.forEach {
            shown.remove(it)
            manager.cancel(tag(it), MESSAGE_ID)
        }
    }

    private fun tag(key: Pair<String, String>) = "${key.first}/${key.second}"

    /** [alert]: a new message, with its sound; false only redraws one already announced. */
    private fun post(key: Pair<String, String>, alert: Boolean) {
        val lines = shown.getValue(key)
        val last = lines.last()
        val picture = pictures[key]
        val style = Notification.MessagingStyle(Person.Builder().setName(context.getString(R.string.me)).build())
        if (last.group) style.setConversationTitle(last.name).isGroupConversation = true
        lines.forEach { line ->
            val person = Person.Builder().setName(line.sender.ifEmpty { line.name }).setKey(line.sender)
            if (!line.group && picture != null) person.setIcon(Icon.createWithBitmap(picture))
            style.addMessage(Notification.MessagingStyle.Message(describe(context, line.type, line.text), line.time, person.build()))
        }
        val builder = Notification.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_chat).setColor(0xFF3DDC97.toInt()).setCategory(Notification.CATEGORY_MESSAGE)
            .setStyle(style).setWhen(last.time).setShowWhen(true).setAutoCancel(true).setOnlyAlertOnce(!alert)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addExtras(Bundle().apply { putString(EXTRA_CHAT, last.chat); putString(EXTRA_ACCOUNT, last.account) })
        picture?.let { builder.setLargeIcon(it) }
        builder.setDeleteIntent(action(ActionReceiver.DISMISSED, last, mutable = false))
        if (last.chat.isNotEmpty()) {
            val icon = Icon.createWithResource(context, R.drawable.ic_chat)
            builder.setContentIntent(
                PendingIntent.getActivity(context, 0, MainActivity.open(context, last.account, last.chat), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            )
            builder.addAction(
                Notification.Action.Builder(icon, context.getString(R.string.reply), action(ActionReceiver.REPLY, last, mutable = true))
                    .addRemoteInput(RemoteInput.Builder(ActionReceiver.TEXT).setLabel(context.getString(R.string.reply)).build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).setAllowGeneratedReplies(true).build()
            )
            builder.addAction(
                Notification.Action.Builder(icon, context.getString(R.string.mark_read), action(ActionReceiver.READ, last, mutable = false))
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ).build()
            )
        }
        manager.notify(tag(key), MESSAGE_ID, builder.build())
    }

    private fun action(name: String, m: Incoming, mutable: Boolean): PendingIntent {
        // The data makes each conversation's intent its own: extras alone do not.
        val intent = Intent(name, Uri.fromParts("wa", "${m.account}/${m.key}", null), context, ActionReceiver::class.java)
            .putExtra(EXTRA_ACCOUNT, m.account).putExtra(EXTRA_CHAT, m.key)
        // Mutable only where the reply's text has to be filled in.
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        const val MESSAGES = "messages"
        const val SERVICE = "service"
        /** The conversation and account of a message notification, for QuickSettings. */
        const val EXTRA_CHAT = "com.carlosrpg.whatsappauto.CHAT"
        const val EXTRA_ACCOUNT = "com.carlosrpg.whatsappauto.ACCOUNT"
        private const val MESSAGE_ID = 2
        private const val MAX_LINES = 8

        /** A message in words: a picture or a voice message is named, with its caption when it has one. */
        fun describe(context: Context, type: String, text: String): String {
            val what = when (type) {
                "image" -> R.string.type_image
                "video", "gif" -> R.string.type_video
                "ptt" -> R.string.type_voice
                "audio" -> R.string.type_audio
                "document" -> R.string.type_document
                "sticker" -> R.string.type_sticker
                "location" -> R.string.type_location
                "vcard", "multi_vcard" -> R.string.type_contact
                "poll_creation" -> R.string.type_poll
                else -> return text
            }
            return listOf(context.getString(what), text).filter { it.isNotBlank() }.joinToString(": ")
        }
    }
}
