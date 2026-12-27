package io.authika.android.core

import io.authika.android.core.SessionState.SignedIn
import io.authika.android.core.SessionState.SignedOut
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.net.HttpURLConnection
import java.net.URI

/** Marks tests that need the synthetic issuer on port 8081. */
interface Live

@Category(Live::class)
class LiveTest {
    private var callback = ""

    /** The issuer signs its fictional user in without interaction, so one request replaces the browser. */
    private val browser = Browser { url, accepts ->
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        assertEquals(303, connection.responseCode)
        callback = connection.getHeaderField("Location")
        callback.takeIf(accepts)
    }

    private fun status(url: String, bearer: String?) = HttpTransport().send(Request(url, bearer)).status

    @Test fun `runs the whole lifecycle in both realms`() = runBlocking<Unit> {
        for (realm in Realm.entries) {
            val vault = MemoryVault()
            val client = AuthikaClient(realm, browser, vault)
            val alice = SignedIn("${realm.name.lowercase()}-alice", true)
            val userinfo = "${realm.issuer}/userinfo"
            assertEquals(alice, client.signIn())
            assertEquals(SessionCheck.ACTIVE, client.check())
            val first = client.tokenFor(userinfo)
            assertEquals(SessionCheck.ACTIVE, client.refresh())
            assertNotEquals(first, client.tokenFor(userinfo))
            assertEquals(401, status(userinfo, first))

            val restarted = AuthikaClient(realm, browser, vault)
            assertEquals(alice, restarted.restore())
            val last = restarted.tokenFor(userinfo)
            assertEquals(200, status(userinfo, last))
            assertEquals(SignedOut(), restarted.signOut())
            assertEquals(401, status(userinfo, last))
            assertNull(vault.stored)
        }
    }

    @Test fun `replaying a spent refresh token ends the session`() = runBlocking<Unit> {
        val vault = MemoryVault()
        val client = AuthikaClient(Realm.EAST, browser, vault)
        client.signIn()
        val spent = vault.stored
        client.refresh()
        assertEquals(SignedOut(Notice.SESSION_ENDED), AuthikaClient(Realm.EAST, browser, MemoryVault(spent)).restore())
        assertEquals(SessionCheck.ENDED, client.check())
    }

    @Test fun `a replayed callback is rejected`() = runBlocking<Unit> {
        AuthikaClient(Realm.EAST, browser, MemoryVault()).signIn()
        val old = callback
        val replay = AuthikaClient(Realm.EAST, { _, _ -> old }, MemoryVault())
        assertEquals(SignedOut(Notice.REJECTED), replay.signIn())
    }
}
