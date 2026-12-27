package io.authika.android.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI

internal class Request(val url: String, val bearer: String? = null, val form: String? = null) {
    override fun toString() = "Request(redacted)"
}

internal class Reply(val status: Int, val body: String) {
    override fun toString() = "Reply($status)"
}

/** The connection failed before any byte of the request left, so a token in it is unspent. */
internal class NotSent : IOException("Issuer unreachable")

internal fun interface Transport {
    @Throws(IOException::class)
    fun send(request: Request): Reply
}

/** Fixed-destination requests without redirects, proxies, caching or retries. */
internal class HttpTransport(private val timeoutMillis: Int = 3000) : Transport {
    override fun send(request: Request): Reply {
        val connection = URI(request.url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            // A reused connection could fail after sending and would blur the NotSent boundary.
            connection.setRequestProperty("Connection", "close")
            request.bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            val body = request.form?.toByteArray(Charsets.UTF_8)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                // Streaming mode stops the platform from silently resending a failed POST.
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                connection.connect()
            } catch (_: IOException) {
                throw NotSent()
            }
            body?.let { bytes -> connection.outputStream.use { it.write(bytes) } }
            val status = connection.responseCode
            return Reply(status, if (status == 200) read(connection) else "")
        } finally {
            connection.disconnect()
        }
    }

    private fun read(connection: HttpURLConnection): String {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        connection.inputStream.use { stream ->
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) return result.toString("UTF-8")
                result.write(buffer, 0, count)
                if (result.size() > LIMIT) throw IOException("Response too large")
            }
        }
    }

    private companion object {
        const val LIMIT = 16384
    }
}
