package io.authika.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import io.authika.android.core.BrowserUnavailable
import kotlinx.coroutines.DisposableHandle

/**
 * Sits below the Custom Tab. The callback removes the tab by returning here. Resuming without a
 * callback means that the user closed the tab.
 */
internal class SignInActivity : Activity() {
    private var visit: SystemBrowser.Visit? = null
    private var completion: DisposableHandle? = null
    private var launched = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        launched = state?.getBoolean(LAUNCHED) ?: false
        visit = SystemBrowser.pending.get()
        completion = visit?.result?.invokeOnCompletion { runOnUiThread(::finish) }
        if (visit == null) finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val callback = intent.dataString ?: return
        visit?.let { if (it.accepts(callback)) it.result.complete(callback) }
    }

    override fun onResume() {
        super.onResume()
        val visit = visit
        if (visit == null || isFinishing) return
        if (launched) {
            visit.result.complete(null)
            return
        }
        launched = true
        try {
            val tab = CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF).build()
            // Without a Custom Tabs browser this opens the default browser as a separate app.
            tab.intent.setPackage(CustomTabsClient.getPackageName(this, null))
            tab.launchUrl(this, visit.url.toUri())
        } catch (_: ActivityNotFoundException) {
            visit.result.completeExceptionally(BrowserUnavailable())
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putBoolean(LAUNCHED, launched)
    }

    override fun onDestroy() {
        completion?.dispose()
        super.onDestroy()
    }

    private companion object {
        const val LAUNCHED = "launched"
    }
}
