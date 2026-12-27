package io.authika.android.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.authika.android.core.AuthikaClient
import io.authika.android.core.Browser
import io.authika.android.core.BrowserUnavailable
import io.authika.android.core.Notice
import io.authika.android.core.Realm
import io.authika.android.core.SessionState
import io.authika.android.core.StoredSession
import io.authika.android.core.TokenVault
import io.authika.android.core.VaultUnavailable
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class SessionTest {
    @get:Rule val rule = createComposeRule()

    private val clicks = mutableListOf<String>()

    @Before fun checks() = rule.enableAccessibilityChecks()

    private class Vault(private val broken: Boolean = false) : TokenVault {
        private fun use() {
            if (broken) throw VaultUnavailable()
        }

        override fun load(): StoredSession? = use().let { null }
        override fun save(session: StoredSession) = use()
        override fun clear() = use()
    }

    private fun panel(state: () -> SessionState) = rule.setContent {
        SignInPanel(state(), { clicks += "in" }, { clicks += "retry" }, { clicks += "out" })
    }

    private fun waitFor(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun everyNoticeIsAnnouncedAndOffersSignIn() {
        var state by mutableStateOf<SessionState>(SessionState.SignedOut())
        panel { state }
        val live = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        for (notice in Notice.entries) {
            state = SessionState.SignedOut(notice)
            val text = rule.onNode(live).assertIsDisplayed().fetchSemanticsNode().config[SemanticsProperties.Text]
            assertEquals(notice.name, true, text.joinToString("").isNotBlank())
            rule.onNodeWithText("Sign in").assert(hasClickAction()).assertHeightIsAtLeast(40.dp).performClick()
        }
        assertEquals(List(Notice.entries.size) { "in" }, clicks)
    }

    @Test fun busyStatesOfferNoSecondSignIn() {
        var state by mutableStateOf<SessionState>(SessionState.Loading)
        panel { state }
        rule.onNodeWithText("Checking your session").assertIsDisplayed()
        rule.onAllNodesWithText("Sign in").assertCountEquals(0)
        state = SessionState.SigningIn
        rule.onNodeWithText("Continue in your browser").assertIsDisplayed()
        rule.onAllNodesWithText("Sign in").assertCountEquals(0)
    }

    @Test fun anUnreachableIssuerOffersRetryAndSignOut() {
        panel { SessionState.Unreachable }
        rule.onNodeWithText("Try again").performClick()
        rule.onNodeWithText("Sign out").performClick()
        assertEquals(listOf("retry", "out"), clicks)
    }

    @Test fun sessionBarWarnsWhenNotRemembered() {
        var remembered by mutableStateOf(true)
        rule.setContent { SessionBar(SessionState.SignedIn("east-alice", remembered), { clicks += "out" }) }
        rule.onNodeWithText("Signed in as east-alice").assertIsDisplayed()
        rule.onAllNodesWithText("You will need to sign in again next time.").assertCountEquals(0)
        remembered = false
        rule.onNodeWithText("You will need to sign in again next time.").assertIsDisplayed()
        rule.onNodeWithText("Sign out").performClick()
        assertEquals(listOf("out"), clicks)
    }

    @Test fun gateReportsCancellationAndSurvivesRecreation() {
        val client = AuthikaClient(Realm.EAST, Browser { _, _ -> null }, Vault())
        val restoration = StateRestorationTester(rule)
        restoration.setContent { AuthikaGate(client) { error("Nobody is signed in") } }
        waitFor("Sign in")
        rule.onNodeWithText("Sign in").performClick()
        waitFor("Sign-in was cancelled.")
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Sign-in was cancelled.").assertIsDisplayed()
    }

    @Test fun gateReportsAMissingBrowser() {
        val client = AuthikaClient(Realm.EAST, Browser { _, _ -> throw BrowserUnavailable() }, Vault())
        rule.setContent { AuthikaGate(client) {} }
        waitFor("Sign in")
        rule.onNodeWithText("Sign in").performClick()
        waitFor("No browser is available to sign in.")
    }

    @Test fun gateOffersARetryWhenStorageIsUnavailable() {
        val client = AuthikaClient(Realm.EAST, Browser { _, _ -> null }, Vault(broken = true))
        rule.setContent { AuthikaGate(client) {} }
        waitFor("Your saved session can’t be read right now.")
        rule.onNodeWithText("Try again").assertIsDisplayed()
        rule.onNodeWithText("Sign in").assertIsDisplayed()
    }
}
