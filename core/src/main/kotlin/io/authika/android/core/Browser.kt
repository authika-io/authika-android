package io.authika.android.core

/** Opens the system browser. Embedded web views are not acceptable implementations. */
public fun interface Browser {
    /**
     * Show [url] and suspend until the browser returns to [AuthikaClient.REDIRECT_URI].
     *
     * Any app can send a callback. Ignore those that [accepts] declines and keep waiting. Return null
     * when the user closes the browser. Close it when the caller cancels.
     */
    public suspend fun open(url: String, accepts: (String) -> Boolean): String?
}

public class BrowserUnavailable : Exception("No usable browser")
