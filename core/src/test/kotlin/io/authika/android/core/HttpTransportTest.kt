package io.authika.android.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class HttpTransportTest {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val transport = HttpTransport(timeoutMillis = 500)

    @After fun stop() = server.stop(0)

    @Test fun `sends forms and bearers`() {
        var seen = ""
        server.createContext("/token") {
            seen = it.requestMethod + it.requestHeaders.getFirst("Content-Type") + String(it.requestBody.readBytes())
            it.sendResponseHeaders(200, 2)
            it.responseBody.use { body -> body.write("{}".toByteArray()) }
        }
        server.createContext("/userinfo") {
            it.sendResponseHeaders(if (it.requestHeaders.getFirst("Authorization") == "Bearer abc") 200 else 401, -1)
            it.close()
        }
        assertEquals("{}", transport.send(Request("$base/token", form = "a=b")).body)
        assertEquals("POSTapplication/x-www-form-urlencodeda=b", seen)
        assertEquals(200, transport.send(Request("$base/userinfo", bearer = "abc")).status)
        assertEquals(401, transport.send(Request("$base/userinfo", bearer = "abd")).status)
    }

    @Test fun `does not follow redirects`() {
        val followed = AtomicInteger()
        server.createContext("/target") { followed.incrementAndGet(); it.sendResponseHeaders(200, -1); it.close() }
        server.createContext("/start") {
            it.responseHeaders.add("Location", "$base/target")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        assertEquals(302, transport.send(Request("$base/start")).status)
        assertEquals(0, followed.get())
    }

    @Test fun `bounds the response size`() {
        server.createContext("/big") {
            it.sendResponseHeaders(200, 0)
            runCatching { it.responseBody.use { body -> body.write(ByteArray(100_000)) } }
        }
        assertThrows(IOException::class.java) { transport.send(Request("$base/big")) }
    }

    @Test fun `a refused connection counts as not sent`() {
        val port = ServerSocket(0).use { it.localPort }
        assertThrows(NotSent::class.java) { transport.send(Request("http://127.0.0.1:$port/token", form = "a=b")) }
    }

    @Test fun `a dropped or silent connection is ambiguous and is never retried`() {
        for (silent in listOf(false, true)) {
            val accepted = AtomicInteger()
            ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { socket ->
                thread(isDaemon = true) {
                    runCatching {
                        while (true) {
                            val peer = socket.accept()
                            accepted.incrementAndGet()
                            peer.getInputStream().read()
                            if (silent) Thread.sleep(1500)
                            peer.close()
                        }
                    }
                }
                val error = assertThrows(IOException::class.java) {
                    transport.send(Request("http://127.0.0.1:${socket.localPort}/token", form = "a=b"))
                }
                assertFalse(error is NotSent)
                Thread.sleep(100)
                assertTrue(accepted.get() == 1)
            }
        }
    }
}
