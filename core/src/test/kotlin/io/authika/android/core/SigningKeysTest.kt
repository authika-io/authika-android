package io.authika.android.core

import com.nimbusds.jose.jwk.RSAKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SigningKeysTest {
    private var seconds = 0L
    private val lookups = AtomicInteger()
    private var answer: () -> Reply = { set(FakeIssuer.KEY) }
    private val keys = SigningKeys("http://issuer", { lookups.incrementAndGet(); answer() }, { seconds * 1_000_000_000 })

    private fun set(vararg keys: RSAKey, private: Boolean = false) =
        Reply(200, """{"keys":[${keys.joinToString { (if (private) it else it.toPublicJWK()).toJSONString() }}]}""")

    @Test fun `caches for sixty seconds`() {
        repeat(3) { assertNotNull(keys.find("one")) }
        seconds = 59
        keys.find("one")
        assertEquals(1, lookups.get())
        seconds = 60
        keys.find("one")
        assertEquals(2, lookups.get())
    }

    @Test fun `limits lookups for unknown keys`() {
        repeat(5) { assertNull(keys.find("two")) }
        assertEquals(1, lookups.get())
        seconds = 5
        answer = { set(FakeIssuer.KEY, FakeIssuer.OTHER) }
        assertNotNull(keys.find("two"))
        assertEquals(2, lookups.get())
    }

    @Test fun `an outage keeps unexpired keys and fails closed afterwards`() {
        keys.find("one")
        answer = { throw IOException() }
        seconds = 10
        assertThrows(IOException::class.java) { keys.find("two") }
        assertNotNull(keys.find("one"))
        seconds = 60
        assertThrows(IOException::class.java) { keys.find("one") }
        assertThrows(IOException::class.java) { keys.find("one") }
        assertEquals(3, lookups.get())
    }

    @Test fun `any unusable answer drops all keys`() {
        val duplicate = RSAKey.Builder(FakeIssuer.OTHER).keyID("one").build()
        for (bad in listOf(set(), set(FakeIssuer.KEY, duplicate), set(FakeIssuer.KEY, private = true), Reply(200, "x"))) {
            seconds += 100
            answer = { set(FakeIssuer.KEY) }
            assertNotNull(keys.find("one"))
            seconds += 60
            answer = { bad }
            assertNull(keys.find("one"))
        }
    }

    @Test fun `concurrent callers share one lookup`() {
        answer = { Thread.sleep(50); set(FakeIssuer.KEY) }
        val pool = Executors.newFixedThreadPool(8)
        val found = List(8) { pool.submit<Any?> { keys.find("one") } }.map { it.get() }
        pool.shutdown()
        assertEquals(8, found.filterNotNull().size)
        assertEquals(1, lookups.get())
    }
}
