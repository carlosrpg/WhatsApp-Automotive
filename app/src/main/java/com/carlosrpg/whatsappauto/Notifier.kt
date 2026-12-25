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
import android.provider.Settings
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
    /** How old it was when the page told of it, in ms, by WhatsApp's own clock. */
    val age: Long = 0,
    /** From a group the person has muted: shown for a moment, never announced, with nothing to do about it. */
    val silent: Boolean = false,
    /** Muting its conversation would do something: WhatsApp allows it, and it is not muted already. */
    val canMute: Boolean = true,
) {
    val key get() = chat.ifEmpty { name }

    companion object {
        fun of(account: String, m: JSONObject) = Incoming(
            account, m.optString("chat"), m.optString("name"), m.optString("sender"), m.optBoolean("group"), m.optString("type"),
            m.optString("text"), m.optLong("time") * 1000, m.optString("id"), m.optLong("age") * 1000, m.optBoolean("silent"),
            m.optBoolean("canMute", true),
        )
    }
}

/**
 * The messages as Android message notifications, one per conversation, in the form Android Auto asks of messaging
 * apps: a conversation style, a reply action that takes text, a mark-as-read action, and, where it can be muted, one
 * that mutes the conversation. The car's own screen does not show them; QuickSettings reads them from here and does.
 * Main thread only.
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
        manager.createNotificationChannel(NotificationChannel(CALLS, context.getString(R.string.channel_calls), NotificationManager.IMPORTANCE_LOW))
        // Left from a process that was killed: whose phone is here now is not known yet.
        manager.activeNotifications.filter { it.tag != null }.forEach { manager.cancel(it.tag, MESSAGE_ID) }
    }

    /** The account [chat] last wrote to, while its message is still unread. */
    fun accountOf(chat: String): String? = if (chat.isEmpty()) null else shown.keys.lastOrNull { it.second == chat }?.first

    /** The newest unread message: what "reply" means with nobody named. */
    fun latest(): Incoming? = shown.values.mapNotNull { it.lastOrNull() }.filter { it.chat.isNotEmpty() && !it.silent }.maxByOrNull { it.time }

    /** False when there was nothing new to it: shown already, seen on screen or swiped away. */
    fun show(message: Incoming): Boolean {
        val key = message.account to message.key
        val before = shown[key].orEmpty()
        if (message.id.isNotEmpty() && (message.id in passed || before.any { it.id == message.id })) return false
        val lines = (before + message).sortedBy { it.time }.takeLast(MAX_LINES)
        if (lines == before) return false
        shown[key] = lines
        post(key, alert = true)
        return true
    }

    /** [message] was on screen as it arrived. False when that was known. */
    fun seen(message: Incoming) = passed.add(message.id)

    /**
     * What keeps a message from reaching the driver, in words to show; null when nothing does. The car's own screen
     * shows no app's notifications: QuickSettings does, and reads them by an access that only adb can give on this car.
     */
    fun blocked(): String? = when {
        !manager.areNotificationsEnabled() || manager.getNotificationChannel(MESSAGES)?.importance == NotificationManager.IMPORTANCE_NONE ->
            context.getString(R.string.notify_blocked)
        context.packageManager.resolveContentProvider("$QUICK_SETTINGS.voice", 0) == null -> context.getString(R.string.quicksettings_no)
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty().split(':').none { it.startsWith("$QUICK_SETTINGS/") } ->
            context.getString(R.string.notify_no_access, ALLOW_LISTENER)
        else -> null
    }

    /** A made-up message to [account], to see that one gets as far as the driver. It names no chat, so it has no reply. */
    fun test(account: String) {
        val app = context.getString(R.string.app_name)
        show(Incoming(account, chat = "", name = app, sender = app, group = false, type = "chat", text = context.getString(R.string.notify_test), time = System.currentTimeMillis()))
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
            // Its type and id ride along, so QuickSettings can play a voice message.
            style.addMessage(Notification.MessagingStyle.Message(describe(context, line.type, line.text), line.time, person.build()).apply {
                extras.putString(EXTRA_TYPE, line.type)
                extras.putString(EXTRA_ID, line.id)
            })
        }
        val builder = Notification.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_chat).setColor(0xFF3DDC97.toInt()).setCategory(Notification.CATEGORY_MESSAGE)
            .setStyle(style).setWhen(last.time).setShowWhen(true).setAutoCancel(true).setOnlyAlertOnce(!alert)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addExtras(Bundle().apply { putString(EXTRA_CHAT, last.chat); putString(EXTRA_ACCOUNT, last.account); putBoolean(EXTRA_SILENT, last.silent) })
        picture?.let { builder.setLargeIcon(it) }
        builder.setDeleteIntent(action(ActionReceiver.DISMISSED, last, mutable = false))
        if (last.chat.isNotEmpty()) {
            builder.setContentIntent(
                PendingIntent.getActivity(context, 0, MainActivity.open(context, last.account, last.chat), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            )
        }
        // A muted group's message is only shown: no buttons.
        if (last.chat.isNotEmpty() && !last.silent) {
            val icon = Icon.createWithResource(context, R.drawable.ic_chat)
            builder.addAction(
                Notification.Action.Builder(icon, context.getString(R.string.reply), action(ActionReceiver.REPLY, last, mutable = true))
                    .addRemoteInput(RemoteInput.Builder(ActionReceiver.TEXT).setLabel(context.getString(R.string.reply)).build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).setAllowGeneratedReplies(true).build()
            )
            builder.addAction(
                Notification.Action.Builder(icon, context.getString(R.string.mark_read), action(ActionReceiver.READ, last, mutable = false))
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ).build()
            )
            if (last.canMute) builder.addAction(
                Notification.Action.Builder(icon, context.getString(R.string.mute), action(ActionReceiver.MUTE, last, mutable = false))
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MUTE).build()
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
        const val CALLS = "calls"
        /** The conversation and account of a message notification, for QuickSettings. */
        const val EXTRA_CHAT = "com.carlosrpg.whatsappauto.CHAT"
        const val EXTRA_ACCOUNT = "com.carlosrpg.whatsappauto.ACCOUNT"
        const val EXTRA_TYPE = "com.carlosrpg.whatsappauto.TYPE"
        const val EXTRA_ID = "com.carlosrpg.whatsappauto.ID"
        const val EXTRA_SILENT = "com.carlosrpg.whatsappauto.SILENT"
        private const val MESSAGE_ID = 2
        private const val QUICK_SETTINGS = "com.carlosrpg.cherry.quicksettings"
        private const val ALLOW_LISTENER = "adb shell cmd notification allow_listener $QUICK_SETTINGS/.nav.QsNotificationListener"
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
