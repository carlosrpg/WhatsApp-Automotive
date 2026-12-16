package com.carlosrpg.whatsappauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogicTest {
    private fun account(id: String, device: String, linked: Boolean = true, lastAlive: Long = 0) = Account(id, id, device, "$id's phone", linked, lastAlive)

    @Test fun accountsSurviveStorage() {
        val list = listOf(account("ana", "AA", lastAlive = 5), account("rui", "BB", linked = false))
        assertEquals(list, Accounts.decode(Accounts.encode(list)))
        assertEquals(emptyList<Account>(), Accounts.decode(null))
    }

    @Test fun keepAlivePicksTheStalestAbsentAccount() {
        val now = 10 * KEEP_ALIVE_MS
        val old = account("old", "AA", lastAlive = 1)
        val older = account("older", "BB", lastAlive = 0)
        assertEquals(older, keepAliveDue(listOf(old, older), emptySet(), now))
        assertEquals(old, keepAliveDue(listOf(old, older), setOf("BB"), now)) // BB's page is open anyway
        assertNull(keepAliveDue(listOf(account("new", "AA", lastAlive = now - 1), account("never linked", "CC", linked = false)), emptySet(), now))
    }

    @Test fun readsTheLinksAssistantsSend() {
        assertEquals(SendRequest("Ana", "oi"), parseSend(null, "Ana", "oi"))
        assertEquals(SendRequest("5511999990000", "oi Ana & Rui"), parseSend("whatsapp://send?phone=5511999990000&text=oi%20Ana%20%26%20Rui", null, null))
        assertEquals(SendRequest("5511999990000", null), parseSend("https://wa.me/5511999990000", null, null))
        assertEquals(SendRequest("5511999990000", "a+b"), parseSend("https://api.whatsapp.com/send?phone=5511999990000&text=a+b", null, null))
        assertEquals(SendRequest("+5511999990000", "oi"), parseSend("smsto:%2B5511999990000", null, "oi"))
        assertEquals(SendRequest(null, "oi"), parseSend(null, " ", "oi"))
    }

    @Test fun namesThePersonAPhoneBelongsTo() {
        assertEquals("Ana", MainActivity.personOf("Ana's iPhone"))
        assertEquals("Ana", MainActivity.personOf("Ana’s Galaxy"))
        assertEquals("Carlos", MainActivity.personOf("iPhone de Carlos"))
        assertEquals("Pixel 9", MainActivity.personOf("Pixel 9"))
    }
}
