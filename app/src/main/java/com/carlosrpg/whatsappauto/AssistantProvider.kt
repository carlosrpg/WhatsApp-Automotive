package com.carlosrpg.whatsappauto

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The voice assistant's way in (QuickSettings): `call(method, json)` with one JSON object in and one out, under "json"
 * in the answer. It reads and sends messages without a screen, so it is for apps signed with this app's key, and for
 * those the driver let in on the People page ([Access]); every other app gets not_allowed, and has the confirm screens
 * ([SendActivity], [ReplyActivity]). Locked accounts do not exist here.
 *
 *   status {}                        {accounts: [{id, name, state}], locked: n}
 *   chats {limit, unread}            {chats: [{id, name, unread, time, muted}]}
 *   messages {chat, limit}           {name, messages: [{sender, mine, text, time}]}
 *   find {to}                        {found: [{id, name}]}
 *   contacts {limit}                 {contacts: [{id, name}]}: everybody, the latest chats first
 *   send {chat, text} or {to, text}  {name, sent: true}, or {sent: false, found: [...]} when several people fit
 *   read {chat}                      {}
 *   call {chat}                      {name}: a voice call is going out, seen or not. The caller asked its user first, and has just
 *                                    started [CallService], without which Android gives an app off screen no microphone
 *   hangup {}                        {}
 *   mute {chat, hours}               {name}: muted in WhatsApp itself, for eight hours unless told
 *
 * Every answer has ok; a failure has error: not_allowed, locked, not_linked, not_ready, no_answer, nobody, no_chat, ... and pages, the
 * state of each account's page, for a log. A find that found nobody has looked: how many chats and contacts there were.
 */
class AssistantProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context!!
        if (context.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            // Checked by Android itself to be of the caller, and it throws when there is none. The first time only puts the app on the list.
            val caller = runCatching { callingPackage }.getOrNull() ?: throw SecurityException("no package")
            if (!context.app.access.allows(caller)) return Bundle().apply { putString("json", JSONObject().put("ok", false).put("error", "not_allowed").toString()) }
        }
        val answer = try {
            val args = JSONObject(arg ?: "{}")
            // A binder thread: the hub and Gecko live on the main one.
            runBlocking { withContext(Dispatchers.Main) { answer(context.app, method, args) } }.put("ok", true)
        } catch (e: WaException) {
            JSONObject().put("ok", false).put("error", e.message).put("pages", context.app.hub.describe())
        } catch (e: JSONException) {
            JSONObject().put("ok", false).put("error", "bad_args")
        }
        return Bundle().apply { putString("json", answer.toString()) }
    }

    private suspend fun answer(app: App, method: String, a: JSONObject): JSONObject = when (method) {
        "status" -> {
            val open = app.hub.unlocked()
            JSONObject().put("locked", app.accounts.list.value.size - open.size).put(
                "accounts",
                JSONArray(open.map { JSONObject().put("id", it.id).put("name", it.name).put("state", app.hub.sessions.value[it.id]?.state?.value?.name ?: "LOADING") }),
            )
        }
        "send" -> {
            val text = a.getString("text").trim()
            if (text.isEmpty()) throw WaException("no_text")
            if (a.has("chat")) app.hub.ask("send", JSONObject().put("chat", a.getString("chat")).put("text", text)).put("sent", true)
            else app.hub.sendTo(a.getString("to"), text)
        }
        "messages" -> app.hub.ask(method, a).also { result ->
            val list = result.getJSONArray("messages")
            for (i in 0 until list.length()) list.getJSONObject(i).let { it.put("text", Notifier.describe(app, it.optString("type"), it.optString("text"))) }
        }
        "hangup" -> JSONObject().also { app.hub.hangUp() }
        "chats", "contacts", "find", "read", "mute", "voice", "call" -> app.hub.ask(method, a)
        else -> throw WaException("unknown_method")
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
