package io.authika.android.core

import io.authika.android.core.SessionState.SignedIn
import io.authika.android.core.SessionState.SignedOut
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class AuthikaClientTest {
    private val issuer = FakeIssuer(Realm.EAST)
    private val vault = MemoryVault()
    private val opened = AtomicInteger()
    private var browse: suspend (String, (String) -> Boolean) -> String? = { url, _ -> issuer.callback(url) }

    private fun client(realm: Realm = Realm.EAST, limit: Long = 60_000) = AuthikaClient(
        realm,
        { url, accepts -> opened.incrementAndGet(); browse(url, accepts) },
        vault, issuer, signInMillis = limit,
    )

    private fun signedIn() = client().also { runBlocking { assertEquals(SignedIn("east-alice", true), it.signIn()) } }

    private fun bearer(client: AuthikaClient) = client.tokenFor("http://127.0.0.1:8081/east/userinfo")

    // Sign-in

    @Test fun `signs in and remembers only the refresh token`() {
        val client = signedIn()
        assertEquals(issuer.grants.single().access, bearer(client))
        assertEquals(issuer.grants.single().refresh, vault.stored?.refreshToken)
        assertEquals("east-alice", vault.stored?.subject)
    }

    @Test fun `each sign-in uses fresh state nonce and challenge`() = runBlocking<Unit> {
        val seen = mutableListOf<Map<String, String>>()
        browse = { url, _ -> seen += FakeIssuer.query(java.net.URI(url).rawQuery); null }
        repeat(2) { client().signIn() }
        for (name in listOf("state", "nonce", "code_challenge")) {
            assertTrue(seen.all { it.getValue(name).matches(Regex("[A-Za-z0-9_-]{43}")) })
            assertNotEquals(seen[0][name], seen[1][name])
        }
        assertFalse(seen.any { "code_verifier" in it })
    }

    @Test fun `closing the browser cancels without contacting the issuer`() = runBlocking<Unit> {
        browse = { _, _ -> null }
        assertEquals(SignedOut(Notice.CANCELLED), client().signIn())
        assertTrue(issuer.requests.isEmpty())
    }

    @Test fun `a missing browser is reported`() = runBlocking<Unit> {
        browse = { _, _ -> throw BrowserUnavailable() }
        assertEquals(SignedOut(Notice.NO_BROWSER), client().signIn())
    }

    @Test fun `an abandoned sign-in times out`() = runBlocking<Unit> {
        browse = { _, _ -> awaitCancellation() }
        assertEquals(SignedOut(Notice.TIMED_OUT), client(limit = 50).signIn())
    }

    @Test fun `rejects altered callbacks before the exchange`() = runBlocking<Unit> {
        val changes = listOf<(String) -> String>(
            { it.replace("state=", "state=x") },
            { it.replace("%2Feast", "%2Fwest") },
            { it.replace("iss=", "other=") },
            { it.replace("code=", "other=") },
            { it + "&code=again" },
            { it + "&state=again" },
            { it + "&error=access_denied" },
            { it + "#fragment" },
            { it + "&bad=%zz" },
            { it.replace("io.authika.demo:/callback", "io.authika.demo://callback") },
            { it.replace("io.authika.demo:/callback", "io.authika.demo:/callback/more") },
            { "" },
        )
        for ((index, change) in changes.withIndex()) {
            browse = { url, _ -> change(issuer.callback(url)) }
            assertEquals("case $index", SignedOut(Notice.REJECTED), client().signIn())
        }
        assertTrue(issuer.requests.isEmpty())
        assertNull(vault.stored)
    }

    @Test fun `the browser can tell foreign callbacks from its own`() = runBlocking<Unit> {
        browse = { url, accepts ->
            val real = issuer.callback(url)
            assertTrue(accepts(real))
            assertFalse(accepts(real.replace("state=", "state=x")))
            assertFalse(accepts("io.authika.demo:/callback"))
            real
        }
        assertEquals(SignedIn("east-alice", true), client().signIn())
    }

    @Test fun `a replayed callback creates no second session`() = runBlocking<Unit> {
        var first: String? = null
        browse = { url, _ -> issuer.callback(url).also { first = it } }
        client().signIn()
        browse = { _, _ -> first }
        assertEquals(SignedOut(Notice.REJECTED), client().signIn())
        assertEquals(1, issuer.grants.size)
    }

    @Test fun `rejects ID tokens that fail verification and ends their grant`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val cases = listOf<() -> Unit>(
            { issuer.claims = { it.issuer(Realm.WEST.issuer) } },
            { issuer.claims = { it.audience("west-native") } },
            { issuer.claims = { it.audience(listOf("east-native", "other")) } },
            { issuer.claims = { it.claim("nonce", "other") } },
            { issuer.claims = { it.subject("") } },
            { issuer.claims = { it.issueTime(Date(now + 90_000)) } },
            { issuer.claims = { it.issueTime(Date(now - 200_000)).expirationTime(Date(now - 90_000)) } },
            { issuer.claims = { it.expirationTime(Date(now + 600_000)) } },
            { issuer.key = FakeIssuer.OTHER },
            { issuer.key = com.nimbusds.jose.jwk.RSAKey.Builder(FakeIssuer.OTHER).keyID("one").build() },
            { issuer.published = emptyList() },
            { issuer.published = List(3) { FakeIssuer.KEY } },
        )
        for ((index, prepare) in cases.withIndex()) {
            issuer.claims = {}
            issuer.key = FakeIssuer.KEY
            issuer.published = listOf(FakeIssuer.KEY)
            prepare()
            assertEquals("case $index", SignedOut(Notice.REJECTED), client().signIn())
            assertFalse("case $index", issuer.grants.last().live)
        }
        assertNull(vault.stored)
    }

    @Test fun `tolerates a device clock one minute off`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        for (shift in listOf(-50_000L, 50_000L)) {
            issuer.claims = { it.issueTime(Date(now + shift)).expirationTime(Date(now + shift + 120_000)) }
            assertEquals(SignedIn("east-alice", true), client().signIn())
        }
    }

    @Test fun `accepts both keys of a rotation`() = runBlocking<Unit> {
        issuer.published = listOf(FakeIssuer.KEY, FakeIssuer.OTHER)
        issuer.key = FakeIssuer.OTHER
        assertEquals(SignedIn("east-alice", true), client().signIn())
    }

    @Test fun `an outage during sign-in is distinct from a rejection`() = runBlocking<Unit> {
        for (path in listOf("/token", "/keys")) {
            issuer.before = { if (it.url.endsWith(path)) throw IOException("secret detail") else null }
            assertEquals(path, SignedOut(Notice.ISSUER_UNAVAILABLE), client().signIn())
        }
        issuer.before = { Reply(503, "") }
        assertEquals(SignedOut(Notice.ISSUER_UNAVAILABLE), client().signIn())
        issuer.before = { Reply(200, "not json") }
        assertEquals(SignedOut(Notice.REJECTED), client().signIn())
        assertNull(vault.stored)
    }

    @Test fun `concurrent sign-ins share one browser visit`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        browse = { url, _ -> gate.await(); issuer.callback(url) }
        val client = client()
        val all = List(8) { async(Dispatchers.Default) { client.signIn() } }
        client.state.first { it == SessionState.SigningIn }
        gate.complete(Unit)
        assertTrue(all.awaitAll().all { it == SignedIn("east-alice", true) })
        assertEquals(1, opened.get())
        assertEquals(1, issuer.grants.size)
    }

    @Test fun `sign-in survives the caller going away`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        browse = { url, _ -> gate.await(); issuer.callback(url) }
        val client = client()
        val screen = launch(Dispatchers.Default) { client.signIn() }
        client.state.first { it == SessionState.SigningIn }
        screen.cancelAndJoin()
        gate.complete(Unit)
        assertEquals(SignedIn("east-alice", true), client.state.first { it is SignedIn })
    }

    @Test fun `signing out abandons a pending sign-in`() = runBlocking<Unit> {
        browse = { _, _ -> awaitCancellation() }
        val client = client()
        val pending = async(Dispatchers.Default) { client.signIn() }
        client.state.first { it == SessionState.SigningIn }
        client.signOut()
        assertEquals(SignedOut(), pending.await())
        assertEquals(SignedOut(), client.state.value)
    }

    // Storage

    @Test fun `works without storage but says so`() = runBlocking<Unit> {
        vault.broken = true
        val client = client()
        assertEquals(SignedOut(Notice.STORAGE_UNAVAILABLE), client.restore())
        assertEquals(SignedIn("east-alice", false), client.signIn())
        assertEquals(SessionCheck.ACTIVE, client.refresh())
        assertEquals(SignedOut(), client.signOut())
    }

    @Test fun `restores a session once by rotating the stored token`() = runBlocking<Unit> {
        signedIn()
        val old = vault.stored!!.refreshToken
        val next = client()
        val all = List(8) { async(Dispatchers.Default) { next.restore() } }.awaitAll()
        assertTrue(all.all { it == SignedIn("east-alice", true) })
        assertEquals(SignedIn("east-alice", true), next.restore())
        assertNotEquals(old, vault.stored!!.refreshToken)
        assertEquals(issuer.grants.single().refresh, vault.stored!!.refreshToken)
        assertEquals(1, issuer.grants.single().spent.size)
    }

    @Test fun `starts signed out when nothing is stored`() = runBlocking<Unit> {
        val client = client()
        assertEquals(SessionState.Loading, client.state.value)
        assertEquals(SignedOut(), client.restore())
        assertTrue(issuer.requests.isEmpty())
    }

    @Test fun `keeps the stored session while offline and recovers`() = runBlocking<Unit> {
        signedIn()
        val client = client()
        issuer.before = { throw NotSent() }
        assertEquals(SessionState.Unreachable, client.restore())
        assertNull(bearer(client))
        issuer.before = { Reply(429, "") }
        assertEquals(SessionState.Unreachable, client.restore())
        issuer.before = { null }
        assertEquals(SignedIn("east-alice", true), client.restore())
    }

    @Test fun `a revoked stored session ends and is erased`() = runBlocking<Unit> {
        signedIn()
        issuer.grants.single().live = false
        assertEquals(SignedOut(Notice.SESSION_ENDED), client().restore())
        assertNull(vault.stored)
    }

    @Test fun `ignores a stored session of another realm`() = runBlocking<Unit> {
        vault.stored = StoredSession(Realm.WEST.issuer, "west-alice", "w".repeat(43))
        assertEquals(SignedOut(), client().restore())
        assertTrue(issuer.requests.isEmpty())
        assertNull(vault.stored)
    }

    @Test fun `erases the spent token when the new one cannot be saved`() = runBlocking<Unit> {
        val saved = object : TokenVault by vault {
            override fun save(session: StoredSession) {
                if (vault.saves.size == 1) throw VaultUnavailable()
                vault.save(session)
            }
        }
        val client = AuthikaClient(Realm.EAST, { url, _ -> issuer.callback(url) }, saved, issuer)
        client.signIn()
        assertEquals(SessionCheck.ACTIVE, client.refresh())
        assertEquals(SignedIn("east-alice", false), client.state.value)
        assertNull(vault.stored)
    }

    // Rotation

    @Test fun `concurrent refreshes share one rotation`() = runBlocking<Unit> {
        val client = signedIn()
        val old = bearer(client)
        val gate = CountDownLatch(1)
        issuer.before = { gate.await(); null }
        val all = List(8) { async(Dispatchers.Default) { client.refresh() } }
        while (issuer.requests.last().url.endsWith("/keys")) Thread.sleep(5)
        assertNull(bearer(client))
        Thread.sleep(100)
        gate.countDown()
        assertTrue(all.awaitAll().all { it == SessionCheck.ACTIVE })
        assertEquals(1, issuer.grants.single().spent.size)
        assertNotEquals(old, bearer(client))
        assertEquals(issuer.grants.single().refresh, vault.stored!!.refreshToken)
    }

    @Test fun `a refresh that never left the device keeps the session`() = runBlocking<Unit> {
        val client = signedIn()
        val token = bearer(client)
        issuer.before = { throw NotSent() }
        assertEquals(SessionCheck.UNKNOWN, client.refresh())
        assertEquals(token, bearer(client))
        issuer.before = { null }
        assertEquals(SessionCheck.ACTIVE, client.refresh())
    }

    @Test fun `a lost refresh response ends the session instead of replaying`() = runBlocking<Unit> {
        val client = signedIn()
        issuer.after = { throw IOException() }
        assertEquals(SessionCheck.ENDED, client.refresh())
        assertEquals(SignedOut(Notice.SESSION_ENDED), client.state.value)
        assertNull(vault.stored)
        issuer.after = {}
        assertEquals(SessionCheck.ENDED, client.refresh())
        assertEquals(1, issuer.paths().count { it == "/token" } - 1)
    }

    @Test fun `rejects a rotation that returns malformed or repeated tokens`() = runBlocking<Unit> {
        for (body in listOf(
            "", "{}", "[]",
            """{"token_type":"mac","access_token":"${"a".repeat(43)}","refresh_token":"${"b".repeat(43)}"}""",
            """{"token_type":"Bearer","access_token":"short","refresh_token":"${"b".repeat(43)}"}""",
            """{"token_type":"Bearer","access_token":"${"a".repeat(43)}"}""",
        )) {
            issuer.before = { null }
            val client = signedIn()
            issuer.before = { Reply(200, body) }
            assertEquals(body, SessionCheck.ENDED, client.refresh())
        }
        issuer.before = { null }
        val client = signedIn()
        val same = issuer.grants.last().refresh
        issuer.before = { Reply(200, """{"token_type":"Bearer","access_token":"${"a".repeat(43)}","refresh_token":"$same"}""") }
        assertEquals(SessionCheck.ENDED, client.refresh())
    }

    // Status

    @Test fun `check renews an expired access token`() = runBlocking<Unit> {
        val client = signedIn()
        assertEquals(SessionCheck.ACTIVE, client.check())
        assertEquals(0, issuer.grants.single().spent.size)
        issuer.grants.single().access = "expired"
        assertEquals(SessionCheck.ACTIVE, client.check())
        assertEquals(1, issuer.grants.single().spent.size)
    }

    @Test fun `check ends a revoked session but keeps one it cannot verify`() = runBlocking<Unit> {
        val client = signedIn()
        issuer.before = { throw IOException() }
        assertEquals(SessionCheck.UNKNOWN, client.check())
        issuer.before = { Reply(503, "") }
        assertEquals(SessionCheck.UNKNOWN, client.check())
        assertTrue(client.state.value is SignedIn)
        issuer.before = { null }
        issuer.grants.single().live = false
        assertEquals(SessionCheck.ENDED, client.check())
        assertEquals(SignedOut(Notice.SESSION_ENDED), client.state.value)
    }

    @Test fun `check ends a session whose subject changed`() = runBlocking<Unit> {
        val client = signedIn()
        issuer.before = { if (it.url.endsWith("/userinfo")) Reply(200, """{"sub":"mallory"}""") else null }
        assertEquals(SessionCheck.ENDED, client.check())
        assertNull(bearer(client))
        assertNull(vault.stored)
    }

    // Sign-out

    @Test fun `sign-out erases local credentials and revokes the grant`() = runBlocking<Unit> {
        val client = signedIn()
        assertEquals(SignedOut(), client.signOut())
        assertNull(bearer(client))
        assertNull(vault.stored)
        assertFalse(issuer.grants.single().live)
        assertEquals(SignedOut(), client().restore())
    }

    @Test fun `sign-out offline erases credentials and reports missing confirmation`() = runBlocking<Unit> {
        val client = signedIn()
        issuer.before = { throw NotSent() }
        assertEquals(SignedOut(Notice.SIGN_OUT_UNCONFIRMED), client.signOut())
        assertNull(vault.stored)
        assertNull(bearer(client))
    }

    @Test fun `sign-out during a rotation revokes the newest token and stores nothing`() = runBlocking<Unit> {
        val client = signedIn()
        val gate = CountDownLatch(1)
        issuer.before = { if (it.url.endsWith("/token")) gate.await(); null }
        val refresh = async(Dispatchers.Default) { client.refresh() }
        while (!issuer.paths().last().endsWith("/token")) Thread.sleep(5)
        val out = async(Dispatchers.Default) { client.signOut() }
        client.state.first { it is SignedOut }
        assertNull(bearer(client))
        gate.countDown()
        assertEquals(SignedOut(), out.await())
        assertEquals(SessionCheck.ENDED, refresh.await())
        assertFalse(issuer.grants.single().live)
        assertNull(vault.stored)
        assertEquals(1, vault.saves.size)
    }

    @Test fun `sign-out works while the issuer was unreachable at start`() = runBlocking<Unit> {
        signedIn()
        val client = client()
        issuer.before = { throw NotSent() }
        client.restore()
        issuer.before = { null }
        assertEquals(SignedOut(), client.signOut())
        assertFalse(issuer.grants.single().live)
        assertNull(vault.stored)
    }

    @Test fun `can sign in again after signing out`() = runBlocking<Unit> {
        val client = signedIn()
        client.signOut()
        assertEquals(SignedIn("east-alice", true), client.signIn())
        assertEquals(2, issuer.grants.size)
    }

    // Isolation and redaction

    @Test fun `releases the bearer only below its own issuer`() {
        val client = signedIn()
        for (url in listOf(
            "http://127.0.0.1:8081/east", "http://127.0.0.1:8081/west/userinfo", "http://127.0.0.1:8081/eastern/x",
            "http://127.0.0.1:8081/east/../west/userinfo", "http://127.0.0.1:8081/east/%2e%2e/west/userinfo",
            "http://127.0.0.1:8081/east/%2E./west/userinfo", "http://127.0.0.1:8081/east/..\\west",
            "http://user@127.0.0.1:8081/east/userinfo", "https://127.0.0.1:8081/east/userinfo",
            "http://127.0.0.1:8081@evil.example/east/userinfo", "http://evil.example/east/userinfo", "", "::",
        )) assertNull(url, client.tokenFor(url))
        assertEquals(issuer.grants.single().access, client.tokenFor("http://127.0.0.1:8081/east/reports?page=1"))
    }

    @Test fun `realms do not share sessions`() = runBlocking<Unit> {
        signedIn()
        val west = FakeIssuer(Realm.WEST)
        val client = AuthikaClient(Realm.WEST, { url, _ -> west.callback(url) }, MemoryVault(), west)
        assertEquals(SignedIn("west-alice", true), client.signIn())
        assertNull(client.tokenFor("http://127.0.0.1:8081/east/userinfo"))
    }

    @Test fun `printed values contain no credentials`() {
        val client = signedIn()
        val grant = issuer.grants.single()
        val printed = listOf(client, client.state.value, vault.stored, issuer.requests, Reply(200, grant.access)).joinToString()
        for (secret in listOf(grant.access, grant.refresh, "code_verifier")) assertFalse(printed.contains(secret))
    }
}
