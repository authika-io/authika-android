package io.authika.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Receives the redirect from the browser and drops every callback that does not belong to a pending sign-in. */
internal class CallbackActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val callback = intent.dataString
        val visit = SystemBrowser.pending.get()
        if (callback != null && visit != null && visit.accepts(callback)) {
            startActivity(
                // The system logs the data of an intent, but not its extras.
                Intent(this, SignInActivity::class.java).putExtra(SignInActivity.CALLBACK, callback).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            )
        }
        finish()
    }
}
