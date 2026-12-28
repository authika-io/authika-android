package io.authika.android.sample

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.authika.android.KeystoreVault
import io.authika.android.SystemBrowser
import io.authika.android.core.AuthikaClient
import io.authika.android.core.Notice
import io.authika.android.core.Realm
import io.authika.android.core.SessionCheck
import io.authika.android.core.SessionState
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI

/** Drives the sample app and the device's real browser against the synthetic issuer. See ci/device-tests.sh. */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context: Context = instrumentation.targetContext
    private val client get() = (context.applicationContext as SampleApplication).client
    private val userinfo = "${Realm.EAST.issuer}/userinfo"

    @Before fun start() {
        launchApp()
    }

    @After fun stop() {
        runBlocking { client.signOut() }
    }

    private fun launchApp() {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
    }

    private fun waitFor(text: String) = assertNotNull(text, device.wait(Until.findObject(By.text(text)), 30_000))

    private fun click(text: String) = device.wait(Until.findObject(By.text(text)), 30_000).click()

    private fun status(bearer: String?): Int {
        val connection = URI(userinfo).toURL().openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $bearer")
        return connection.responseCode.also { connection.disconnect() }
    }

    /** Fails with what is on the screen instead of waiting forever. */
    private suspend fun <T> Deferred<T>.orFail(): T = try {
        withTimeout(20_000) { await() }
    } catch (_: TimeoutCancellationException) {
        val hierarchy = ByteArrayOutputStream().also(device::dumpWindowHierarchy).toString()
        val texts = Regex("(?:text|content-desc)=\"([^\"]+)\"").findAll(hierarchy).map { it.groupValues[1] }.toList()
        val activities = device.executeShellCommand("dumpsys activity activities").lines()
            .filter { "Hist " in it || "ResumedActivity" in it }.joinToString("\n") { it.trim() }
        throw AssertionError("No result. On screen: $texts\n$activities")
    }

    private fun browserInFront() = assertTrue(device.wait(Until.hasObject(By.pkg(BROWSER).textContains(ERROR)), 30_000))

    @Test fun signsInRefreshesRestoresAndSignsOut() {
        click("Sign in")
        waitFor("Signed in as east-alice")
        val first = client.tokenFor(userinfo)
        assertEquals(200, status(first))
        runBlocking { assertEquals(SessionCheck.ACTIVE, client.refresh()) }
        val second = client.tokenFor(userinfo)
        assertNotEquals(first, second)
        assertEquals(401, status(first))

        // A new client reads what a restarted process would read.
        val restarted = AuthikaClient(Realm.EAST, SystemBrowser(context), KeystoreVault(context, Realm.EAST))
        runBlocking { assertEquals(SessionState.SignedIn("east-alice", true), restarted.restore()) }
        val third = restarted.tokenFor(userinfo)
        assertEquals(200, status(third))

        runBlocking { restarted.signOut() }
        assertEquals(401, status(third))
        assertNull(KeystoreVault(context, Realm.EAST).load())
        // The first client learns about it when the app returns to the foreground.
        device.pressHome()
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("Your session has ended. Sign in again.")
    }

    @Test fun signsOutFromTheScreen() {
        click("Sign in")
        waitFor("Signed in as east-alice")
        val token = client.tokenFor(userinfo)
        click("Sign out")
        waitFor("Sign in")
        assertEquals(401, status(token))
        assertNull(KeystoreVault(context, Realm.EAST).load())
    }

    @Test fun closingTheBrowserCancels() = runBlocking {
        val result = async(Dispatchers.Default) { SystemBrowser(context).open(BLANK) { false } }
        browserInFront()
        // On Android 16 the emulator's Chrome did not react to an injected back key, so use its close button.
        device.findObject(By.pkg(BROWSER).desc("Close tab")).click()
        assertNull(result.orFail())
    }

    @Test fun ignoresForeignCallbacks() = runBlocking {
        val expected = "io.authika.demo:/callback?state=expected"
        val result = async(Dispatchers.Default) { SystemBrowser(context).open(BLANK) { it == expected } }
        browserInFront()
        send("io.authika.demo:/callback?state=forged")
        delay(3_000)
        assertFalse(result.isCompleted)
        send(expected)
        assertEquals(expected, result.orFail())
    }

    @Test fun aCallbackWithoutASignInDoesNothing() {
        waitFor("Sign in")
        send("io.authika.demo:/callback?code=forged&state=forged")
        waitFor("Sign in")
        assertTrue(client.state.value is SessionState.SignedOut)
        assertNotEquals(SessionState.SignedOut(Notice.REJECTED), client.state.value)
    }

    /** Sends the callback from the shell, like another app would. */
    private fun send(callback: String) {
        device.executeShellCommand("am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d ${Uri.parse(callback)}")
    }

    private companion object {
        const val BROWSER = "com.android.chrome"
        // Nothing listens here, so the browser stays open on an error page.
        const val BLANK = "http://127.0.0.1:8099/"
        const val ERROR = "ERR_CONNECTION_REFUSED"
    }
}
