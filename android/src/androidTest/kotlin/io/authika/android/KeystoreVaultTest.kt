package io.authika.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.authika.android.core.Realm
import io.authika.android.core.StoredSession
import io.authika.android.core.VaultUnavailable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class KeystoreVaultTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(context.noBackupFilesDir, "authika")
    private val file = File(folder, "EAST")
    private val vault = KeystoreVault(context, Realm.EAST)
    private val token = "r".repeat(43)

    private fun session(refresh: String = token) = StoredSession(Realm.EAST.issuer, "east-alice", refresh)

    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Before @After fun reset() {
        folder.deleteRecursively()
        Realm.entries.forEach { keys().deleteEntry("authika.${it.name}") }
    }

    @Test fun survivesARestartWithoutPlaintext() {
        assertNull(vault.load())
        vault.save(session())
        val loaded = KeystoreVault(context, Realm.EAST).load()!!
        assertEquals(Realm.EAST.issuer, loaded.issuer)
        assertEquals("east-alice", loaded.subject)
        assertEquals(token, loaded.refreshToken)
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains(token) || raw.contains("alice"))
        assertNull(keys().getKey("authika.EAST", null).encoded)
    }

    @Test fun rotationReplacesTheToken() {
        vault.save(session())
        val first = file.readBytes()
        vault.save(session("n".repeat(43)))
        assertEquals("n".repeat(43), vault.load()!!.refreshToken)
        assertFalse(first.contentEquals(file.readBytes()))
        assertEquals(listOf("EAST"), folder.list()!!.toList())
    }

    @Test fun clearingRemovesFileAndKey() {
        vault.save(session())
        vault.clear()
        assertNull(vault.load())
        assertFalse(file.exists())
        assertFalse(keys().containsAlias("authika.EAST"))
        vault.clear()
    }

    @Test fun alteredContentIsErased() {
        for (change in listOf<(ByteArray) -> ByteArray>(
            { it.apply { this[size - 1] = (this[size - 1] + 1).toByte() } },
            { it.copyOf(5) },
            { ByteArray(0) },
        )) {
            vault.save(session())
            file.writeBytes(change(file.readBytes()))
            assertNull(vault.load())
            assertFalse(file.exists())
        }
    }

    @Test fun aLostKeyIsRecoverable() {
        vault.save(session())
        keys().deleteEntry("authika.EAST")
        assertNull(vault.load())
        vault.save(session())
        assertNotNull(vault.load())
    }

    @Test fun realmsAreIsolated() {
        val west = KeystoreVault(context, Realm.WEST)
        vault.save(session())
        assertNull(west.load())
        // A file copied between realms fails authentication.
        file.copyTo(File(folder, "WEST"))
        assertNull(west.load())
        west.save(StoredSession(Realm.WEST.issuer, "west-alice", token))
        west.clear()
        assertNotNull(vault.load())
        assertThrows(VaultUnavailable::class.java) { west.save(session()) }
    }

    @Test fun reportsUnavailableStorageWithoutDetails() {
        folder.writeText("not a directory")
        val error = assertThrows(VaultUnavailable::class.java) { vault.save(session()) }
        assertNull(error.cause)
        assertFalse(error.toString().contains(token))
    }

    @Test fun concurrentWritersLeaveOneCompleteSession() {
        val tokens = ('a'..'h').map { "$it".repeat(43) }
        tokens.map { thread { KeystoreVault(context, Realm.EAST).save(session(it)) } }.forEach { it.join() }
        assertTrue(vault.load()!!.refreshToken in tokens)
    }
}
