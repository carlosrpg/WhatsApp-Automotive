package com.carlosrpg.whatsappauto

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** An app that asked for the messages. [cert] is who signed it: another app under the same name is not this one. */
data class Guest(val app: String, val label: String, val cert: String, val allowed: Boolean = false)

/**
 * Which apps signed by others may use [AssistantProvider]. An app gets on the list by asking, and in by the driver's
 * yes on the People page: the car has no usable screen for Android's own permissions.
 */
class Access(private val context: Context) {
    private val prefs = context.getSharedPreferences("access", Context.MODE_PRIVATE)
    private val _guests = MutableStateFlow(decode(prefs.getString("guests", null)))
    val guests: StateFlow<List<Guest>> = _guests.asStateFlow()

    /** Whether [app] may come in; one not seen before is put on the list to be decided on. On any thread. */
    @Synchronized
    fun allows(app: String): Boolean {
        val pm = context.packageManager
        val info = try {
            pm.getPackageInfo(app, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (e: PackageManager.NameNotFoundException) {
            return false
        }
        val signers = info.signingInfo?.apkContentsSigners.orEmpty()
        if (signers.isEmpty()) return false
        val cert = signers.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.sorted().joinToString()
        val label = info.applicationInfo?.loadLabel(pm)?.toString() ?: app
        val (next, allowed) = seen(_guests.value, Guest(app, label, cert))
        if (next != _guests.value) save(next)
        return allowed
    }

    @Synchronized
    fun set(app: String, allowed: Boolean) = save(_guests.value.map { if (it.app == app) it.copy(allowed = allowed) else it })

    private fun save(next: List<Guest>) {
        _guests.value = next
        prefs.edit().putString("guests", encode(next)).apply()
    }

    companion object {
        /** The list once [asking] has asked, and whether it is let in. Signed by someone else than before, it starts over. */
        internal fun seen(list: List<Guest>, asking: Guest): Pair<List<Guest>, Boolean> {
            val known = list.firstOrNull { it.app == asking.app && it.cert == asking.cert }
            return if (known != null) list to known.allowed else (list.filter { it.app != asking.app } + asking.copy(allowed = false)) to false
        }

        internal fun encode(list: List<Guest>): String =
            JSONArray(list.map { JSONObject().put("app", it.app).put("label", it.label).put("cert", it.cert).put("allowed", it.allowed) }).toString()

        internal fun decode(json: String?): List<Guest> {
            val a = JSONArray(json ?: return emptyList())
            return (0 until a.length()).map(a::getJSONObject).map { Guest(it.getString("app"), it.getString("label"), it.getString("cert"), it.getBoolean("allowed")) }
        }
    }
}
