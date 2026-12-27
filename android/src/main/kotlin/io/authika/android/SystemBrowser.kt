package io.authika.android

import android.content.Context
import android.content.Intent
import io.authika.android.core.Browser
import io.authika.android.core.BrowserUnavailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** Shows sign-in pages in the user's browser as a Custom Tab. One sign-in at a time per process. */
public class SystemBrowser(context: Context) : Browser {
    private val context = context.applicationContext

    override suspend fun open(url: String, accepts: (String) -> Boolean): String? {
        val visit = Visit(url, accepts)
        if (!pending.compareAndSet(null, visit)) throw BrowserUnavailable()
        try {
            withContext(Dispatchers.Main) {
                context.startActivity(
                    Intent(context, SignInActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return visit.result.await()
        } finally {
            pending.set(null)
            // Closes the activity, and the Custom Tab with it, if the caller gave up.
            visit.result.cancel()
        }
    }

    /** Kept in memory only. After process death a late callback finds nothing and is dropped. */
    internal class Visit(val url: String, val accepts: (String) -> Boolean) {
        val result = CompletableDeferred<String?>()
    }

    internal companion object {
        val pending = AtomicReference<Visit?>()
    }
}
