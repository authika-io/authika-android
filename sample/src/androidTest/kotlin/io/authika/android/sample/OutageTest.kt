package io.authika.android.sample

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.authika.android.KeystoreVault
import io.authika.android.SystemBrowser
import io.authika.android.core.AuthikaClient
import io.authika.android.core.Notice
import io.authika.android.core.Realm
import io.authika.android.core.SessionState
import io.authika.android.core.StoredSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Marks tests that need the issuer to be unreachable. */
annotation class Offline

@Offline
@RunWith(AndroidJUnit4::class)
class OutageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun keepsTheStoredSessionUntilTheUserSignsOut() = runBlocking<Unit> {
        val vault = KeystoreVault(context, Realm.WEST)
        vault.save(StoredSession(Realm.WEST.issuer, "west-alice", "r".repeat(43)))
        val client = AuthikaClient(Realm.WEST, SystemBrowser(context), vault)
        assertEquals(SessionState.Unreachable, client.restore())
        assertNotNull(vault.load())
        assertEquals(SessionState.SignedOut(Notice.SIGN_OUT_UNCONFIRMED), client.signOut())
        assertNull(vault.load())
    }
}
