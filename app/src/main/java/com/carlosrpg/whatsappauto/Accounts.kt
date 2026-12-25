package com.carlosrpg.whatsappauto

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One person's WhatsApp, tied to the Bluetooth device that unlocks it. The tie is made once and never changes:
 * another phone means removing the account and linking again, so nobody can move someone's account to their phone.
 *
 * @property id also the name of the account's own browser storage: no account can reach another's.
 * @property linked WhatsApp was signed in the last time it was opened.
 * @property lastAlive when it was last seen signed in, in ms; what [keepAliveDue] goes by.
 * @property hereSince when its phone came into the car, and [hereLast] when it was last seen there: in ms since the car
 *   started (`SystemClock.elapsedRealtime`), never by the time of day, which on a car can be wrong, and can jump.
 */
data class Account(
    val id: String,
    val name: String,
    val device: String,
    val deviceName: String,
    val linked: Boolean = false,
    val lastAlive: Long = 0,
    val hereSince: Long = 0,
    val hereLast: Long = 0,
) {
    /** Its phone is here at [now]: still the same pairing after a short gap, such as a blink of the link or this app starting again. */
    fun here(now: Long) = copy(hereSince = if (now - hereLast in 0..STAY_GAP_MS) hereSince else now, hereLast = now)

    /** A message [age] ms old at [now] came while its phone was in the car; what came while the driver was away never shows. */
    fun cameWhileHere(age: Long, now: Long) = hereSince > 0 && age <= now - hereSince + CLOCK_SLACK_MS
}

class Accounts(context: Context) {
    private val prefs = context.getSharedPreferences("accounts", Context.MODE_PRIVATE)
    private val _list = MutableStateFlow(decode(prefs.getString("list", null)))
    val list: StateFlow<List<Account>> = _list.asStateFlow()

    /** WhatsApp's page rearranged for the car; off shows it as it is, should an update of theirs break the layout. */
    private val _carLayout = MutableStateFlow(prefs.getBoolean("car_layout", true))
    val carLayout: StateFlow<Boolean> = _carLayout.asStateFlow()

    fun setCarLayout(on: Boolean) {
        _carLayout.value = on
        prefs.edit().putBoolean("car_layout", on).apply()
    }

    /** The id the next person added will get: kept until then, so the page opened ahead for it finds its files again. */
    fun nextId(): String = prefs.getString("next", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("next", it).apply() }

    fun add(account: Account) {
        save(_list.value + account)
        prefs.edit().remove("next").apply()
    }
    fun remove(id: String) = save(_list.value.filter { it.id != id })
    fun update(id: String, change: (Account) -> Account) = save(_list.value.map { if (it.id == id) change(it) else it })

    private fun save(next: List<Account>) {
        _list.value = next
        prefs.edit().putString("list", encode(next)).apply()
    }

    companion object {
        internal fun encode(list: List<Account>): String = JSONArray(
            list.map {
                JSONObject().put("id", it.id).put("name", it.name).put("device", it.device).put("deviceName", it.deviceName)
                    .put("linked", it.linked).put("lastAlive", it.lastAlive)
                    .put("hereSince", it.hereSince).put("hereLast", it.hereLast)
            }
        ).toString()

        internal fun decode(json: String?): List<Account> {
            val a = JSONArray(json ?: return emptyList())
            return (0 until a.length()).map(a::getJSONObject).map {
                Account(
                    it.getString("id"), it.getString("name"), it.getString("device"), it.getString("deviceName"), it.optBoolean("linked"),
                    it.optLong("lastAlive"), it.optLong("hereSince"), it.optLong("hereLast"),
                )
            }
        }
    }
}

/**
 * The account whose sign-in most needs refreshing: linked, its phone not here (a connected one is open anyway), and
 * not seen signed in for [KEEP_ALIVE_MS]. WhatsApp signs a linked device out after weeks without it.
 */
internal fun keepAliveDue(accounts: List<Account>, connected: Set<String>, now: Long): Account? =
    accounts.filter { it.linked && it.device !in connected && now - it.lastAlive >= KEEP_ALIVE_MS }.minByOrNull { it.lastAlive }

/** Whether a page that began to load at [opened] is to clear out old messages at [now], in ms since the car started; [tidied]: when it last did, or 0. */
internal fun tidyDue(opened: Long, tidied: Long, now: Long) = if (tidied == 0L) now - opened >= FIRST_TIDY_MS else now - tidied >= TIDY_MS

/** WhatsApp catches up on what it missed first: that is what the driver is waiting for. */
internal const val FIRST_TIDY_MS = 3 * 60_000L
internal const val TIDY_MS = 12 * 60 * 60_000L

/** Away this long or less is a blink of the link, or this app restarted, not the driver leaving with the phone. */
internal const val STAY_GAP_MS = 2 * 60_000L

/** A message's time is told in whole seconds, and it is a moment on its way. */
internal const val CLOCK_SLACK_MS = 30_000L

internal const val KEEP_ALIVE_MS = 12 * 60 * 60_000L
