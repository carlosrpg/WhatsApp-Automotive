package com.carlosrpg.whatsappauto

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * One person's WhatsApp, tied to the Bluetooth device that unlocks it. The tie is made once and never changes:
 * another phone means removing the account and linking again, so nobody can move someone's account to their phone.
 *
 * @property id also the name of the account's own browser storage: no account can reach another's.
 * @property linked WhatsApp was signed in the last time it was opened.
 * @property lastAlive when it was last seen signed in, in ms; what [keepAliveDue] goes by.
 */
data class Account(
    val id: String,
    val name: String,
    val device: String,
    val deviceName: String,
    val linked: Boolean = false,
    val lastAlive: Long = 0,
)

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

    fun add(account: Account) = save(_list.value + account)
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
            }
        ).toString()

        internal fun decode(json: String?): List<Account> {
            val a = JSONArray(json ?: return emptyList())
            return (0 until a.length()).map(a::getJSONObject).map {
                Account(it.getString("id"), it.getString("name"), it.getString("device"), it.getString("deviceName"), it.optBoolean("linked"), it.optLong("lastAlive"))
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

internal const val KEEP_ALIVE_MS = 12 * 60 * 60_000L
