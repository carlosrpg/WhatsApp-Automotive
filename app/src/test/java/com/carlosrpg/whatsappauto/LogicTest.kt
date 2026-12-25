package com.carlosrpg.whatsappauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    private fun account(id: String, device: String, linked: Boolean = true, lastAlive: Long = 0) = Account(id, id, device, "$id's phone", linked, lastAlive)

    @Test fun accountsSurviveStorage() {
        val list = listOf(account("ana", "AA", lastAlive = 5), account("rui", "BB", linked = false))
        assertEquals(list, Accounts.decode(Accounts.encode(list)))
        assertEquals(emptyList<Account>(), Accounts.decode(null))
    }

    @Test fun anAppIsLetInOnlyByAYesAndOnlyAsSignedThen() {
        val asking = Guest("com.other", "Other", "cert", allowed = true) // whatever it says of itself
        val (listed, first) = Access.seen(emptyList(), asking)
        assertFalse(first)
        assertFalse(Access.seen(listed, asking).second)
        val allowed = Access.decode(Access.encode(listed.map { it.copy(allowed = true) }))
        assertTrue(Access.seen(allowed, asking).second)
        val (after, impostor) = Access.seen(allowed, asking.copy(cert = "another"))
        assertFalse(impostor)
        assertEquals(listOf(Guest("com.other", "Other", "another")), after)
    }

    @Test fun keepAlivePicksTheStalestAbsentAccount() {
        val now = 10 * KEEP_ALIVE_MS
        val old = account("old", "AA", lastAlive = 1)
        val older = account("older", "BB", lastAlive = 0)
        assertEquals(older, keepAliveDue(listOf(old, older), emptySet(), now))
        assertEquals(old, keepAliveDue(listOf(old, older), setOf("BB"), now)) // BB's page is open anyway
        assertNull(keepAliveDue(listOf(account("new", "AA", lastAlive = now - 1), account("never linked", "CC", linked = false)), emptySet(), now))
    }

    @Test fun oldMessagesAreClearedOnceThePageHasSettledThenTwiceADay() {
        assertFalse(tidyDue(opened = 1_000, tidied = 0, now = 1_000 + FIRST_TIDY_MS - 1))
        assertTrue(tidyDue(opened = 1_000, tidied = 0, now = 1_000 + FIRST_TIDY_MS))
        assertFalse(tidyDue(opened = 1_000, tidied = 500_000, now = 500_000 + TIDY_MS - 1))
        assertTrue(tidyDue(opened = 1_000, tidied = 500_000, now = 500_000 + TIDY_MS))
    }

    @Test fun sizesAreAddedUpAcrossFolders() {
        val dir = java.nio.file.Files.createTempDirectory("size").toFile()
        java.io.File(dir, "a").writeBytes(ByteArray(10))
        java.io.File(dir, "b/c").apply { mkdirs() }.resolve("d").writeBytes(ByteArray(5))
        assertEquals(15L, Storage.sizeOf(dir))
        assertEquals(0L, Storage.sizeOf(java.io.File(dir, "gone")))
        dir.deleteRecursively()
    }

    @Test fun aShortGapIsStillTheSameDrive() {
        val start = 100 * STAY_GAP_MS
        val came = account("ana", "AA").here(start)
        assertEquals(start, came.hereSince)
        val blinked = came.here(start + STAY_GAP_MS)
        assertEquals(start, blinked.hereSince)
        assertEquals(start + 3 * STAY_GAP_MS, blinked.here(start + 3 * STAY_GAP_MS).hereSince)
    }

    @Test fun onlyWhatCameWhileThePhoneWasHereShows() {
        val start = 100 * STAY_GAP_MS
        val came = account("ana", "AA").here(start)
        val now = start + 60_000
        assertTrue(came.cameWhileHere(age = 0, now))
        assertTrue(came.cameWhileHere(age = 60_000 + CLOCK_SLACK_MS, now)) // its time is told roughly
        assertFalse(came.cameWhileHere(age = 60_000 + CLOCK_SLACK_MS + 1, now))
        assertFalse(account("ana", "AA").cameWhileHere(age = 0, now)) // never here
        // Back after the driver left with the phone: what came meanwhile stays out.
        val back = start + 5 * STAY_GAP_MS
        assertFalse(came.here(back).cameWhileHere(age = 3 * STAY_GAP_MS, back))
    }

    @Test fun aCarStartedAgainIsANewDrive() {
        // The count of ms since the car started begins anew: nothing is held to be here since before that.
        val came = account("ana", "AA").here(50 * STAY_GAP_MS).here(1_000)
        assertEquals(1_000, came.hereSince)
        assertFalse(came.cameWhileHere(age = 10 * STAY_GAP_MS, now = 2_000))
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

    @Test fun theMusicGoesWellUnderAVoiceButNotOut() {
        assertEquals(listOf(0, 1, 1, 2, 4, 12), listOf(0, 1, 2, 6, 12, 31).map(MusicLevel::lowered))
    }

    @Test fun theChimeStartsAndEndsInSilence() {
        val chime = Sound.chimeSamples()
        assertEquals(24_000 * 3 / 10, chime.size)
        assertEquals(0, chime.first().toInt())
        assertTrue(kotlin.math.abs(chime.last().toInt()) < 10)
        assertTrue(chime.any { it > 5_000 })
    }
}
