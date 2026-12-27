package io.authika.android.core

import com.nimbusds.jose.util.JSONObjectUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * Signs a user of one synthetic realm in through the system browser and keeps the session.
 *
 * Create one instance per realm and process. Operations continue when the calling screen goes away, and
 * concurrent calls of the same operation share one result.
 */
public class AuthikaClient internal constructor(
    public val realm: Realm,
    private val browser: Browser,
    private val vault: TokenVault,
    private val transport: Transport,
    private val signInMillis: Long = 60_000,
) {
    public constructor(realm: Realm, browser: Browser, vault: TokenVault) : this(realm, browser, vault, HttpTransport())

    private class Tokens(val access: String, val refresh: String, val id: String?)

    /** [access] is null for a restored session that has not been renewed yet. */
    private class Grant(val subject: String, val refresh: String, val access: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keys = SigningKeys(realm.issuer, transport)
    private val states = MutableStateFlow<SessionState>(SessionState.Loading)

    /** Serializes everything that reads or replaces [grant]. */
    private val operations = Mutex()
    private var grant: Grant? = null

    /** Guards the fields below and every change of [states]. */
    private val lock = Any()
    private var bearer: String? = null
    private var visit: Job? = null
    private var leaving = 0

    private val restoring = Shared<SessionState>()
    private val signingIn = Shared<SessionState>()
    private val refreshing = Shared<SessionCheck>()

    public val state: StateFlow<SessionState> = states.asStateFlow()

    /** Resume a stored session. Call it at start and to retry after [SessionState.Unreachable]. */
    public suspend fun restore(): SessionState = restoring.run {
        val retry = when (val now = states.value) {
            SessionState.Loading, SessionState.Unreachable -> true
            is SessionState.SignedOut -> now.notice == Notice.STORAGE_UNAVAILABLE
            else -> false
        }
        if (retry) resume()
        states.value
    }

    /** Open the browser unless a session already exists. */
    public suspend fun signIn(): SessionState = signingIn.run {
        if (states.value !is SessionState.SignedIn && show(SessionState.SigningIn)) authorize()
        states.value
    }

    /** Rotate the tokens now. */
    public suspend fun refresh(): SessionCheck = refreshing.run { rotate() }

    /** Ask the issuer whether the session is still valid, renewing an expired access token once. */
    public suspend fun check(): SessionCheck = scope.async { operations.withLock { verify() } }.await()

    /**
     * End the session. Local access ends at once, also during a sign-in or rotation.
     *
     * [Notice.SIGN_OUT_UNCONFIRMED] in the result means the issuer did not confirm the revocation.
     */
    public suspend fun signOut(): SessionState {
        synchronized(lock) {
            leaving++
            bearer = null
            states.value = SessionState.SignedOut()
            visit?.cancel()
        }
        return scope.async { operations.withLock { leave() } }.await()
    }

    /** The access token for a request to [url], or null unless the URL is below this realm's issuer. */
    public fun tokenFor(url: String): String? {
        val target = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        // The comparison uses the text that is sent. Refuse paths that a server could resolve elsewhere.
        val path = target.path ?: return null
        if (!url.startsWith(realm.issuer + "/") || path.split("/").any { it == "." || it == ".." }) return null
        return synchronized(lock) { bearer }
    }

    override fun toString(): String = "AuthikaClient($realm)"

    // Everything below runs while holding [operations].

    private suspend fun resume() {
        val current = grant ?: try {
            val stored = vault.load()
            if (stored == null || stored.issuer != realm.issuer) {
                if (stored != null) vault.clear()
                show(SessionState.SignedOut())
                return
            }
            Grant(stored.subject, stored.refreshToken, null).also { grant = it }
        } catch (_: VaultUnavailable) {
            show(SessionState.SignedOut(Notice.STORAGE_UNAVAILABLE))
            return
        }
        renew(current)
    }

    private suspend fun authorize() {
        val authorization = Authorization(realm)
        val tokens: Tokens
        try {
            val callback = visit(authorization)
            if (callback == null) {
                show(SessionState.SignedOut(Notice.CANCELLED))
                return
            }
            tokens = tokens(transport.send(Request("${realm.issuer}/token", form = authorization.redeem(callback))))
        } catch (error: Exception) {
            show(SessionState.SignedOut(notice(error)))
            return
        }
        try {
            val subject = authorization.subject(tokens.id ?: throw Rejected(), keys)
            accept(Grant(subject, tokens.refresh, tokens.access))
        } catch (error: Exception) {
            // The issuer already opened a session that nobody will use.
            revoke(tokens.refresh)
            show(SessionState.SignedOut(notice(error)))
        }
    }

    /** Null when the user or a sign-out ended the visit. */
    private suspend fun visit(authorization: Authorization): String? {
        val visit = scope.async {
            withTimeout(signInMillis) { browser.open(authorization.url, authorization::accepts) }
        }
        synchronized(lock) {
            this.visit = visit
            if (leaving > 0) visit.cancel()
        }
        try {
            return visit.await()
        } catch (error: kotlinx.coroutines.CancellationException) {
            if (error is TimeoutCancellationException) throw error
            return null
        } finally {
            synchronized(lock) { this.visit = null }
        }
    }

    private fun notice(error: Exception) = when (error) {
        is TimeoutCancellationException -> Notice.TIMED_OUT
        is BrowserUnavailable -> Notice.NO_BROWSER
        is IOException -> Notice.ISSUER_UNAVAILABLE
        else -> Notice.REJECTED
    }

    private fun rotate(): SessionCheck = grant?.let(::renew) ?: SessionCheck.ENDED

    private fun renew(current: Grant): SessionCheck {
        synchronized(lock) { bearer = null }
        val next = try {
            val form = Authorization.form(
                "grant_type" to "refresh_token",
                "client_id" to realm.clientId,
                "refresh_token" to current.refresh,
            )
            val reply = transport.send(Request("${realm.issuer}/token", form = form))
            // The issuer refuses requests over its budget before it looks at the token.
            if (reply.status == 429) throw NotSent()
            tokens(reply).also { if (it.refresh == current.refresh || it.access == current.access) throw Rejected() }
        } catch (_: NotSent) {
            // The token is unspent, so the session can continue later.
            if (current.access == null) {
                show(SessionState.Unreachable)
            } else {
                synchronized(lock) { if (leaving == 0) bearer = current.access }
            }
            return SessionCheck.UNKNOWN
        } catch (_: Exception) {
            // The token may be spent. Sending it again would look like theft to the issuer.
            return end()
        }
        return if (accept(Grant(current.subject, next.refresh, next.access))) SessionCheck.ACTIVE else SessionCheck.ENDED
    }

    private fun verify(): SessionCheck {
        val current = grant ?: return SessionCheck.ENDED
        if (current.access == null) return renew(current)
        val reply = try {
            transport.send(Request("${realm.issuer}/userinfo", bearer = current.access))
        } catch (_: IOException) {
            return SessionCheck.UNKNOWN
        }
        return when (reply.status) {
            200 -> if (json(reply.body)?.get("sub") == current.subject) SessionCheck.ACTIVE else end()
            401 -> renew(current)
            else -> SessionCheck.UNKNOWN
        }
    }

    /** Install a grant. Return false when a sign-out is waiting, which then revokes it. */
    private fun accept(next: Grant): Boolean {
        grant = next
        if (synchronized(lock) { leaving > 0 }) return false
        val remembered = try {
            vault.save(StoredSession(realm.issuer, next.subject, next.refresh))
            true
        } catch (_: VaultUnavailable) {
            // Whatever is still stored is spent.
            erase()
            false
        }
        return synchronized(lock) {
            show(SessionState.SignedIn(next.subject, remembered)).also { if (it) bearer = next.access }
        }
    }

    private fun end(): SessionCheck {
        grant = null
        synchronized(lock) { bearer = null }
        erase()
        show(SessionState.SignedOut(Notice.SESSION_ENDED))
        return SessionCheck.ENDED
    }

    private fun leave(): SessionState {
        // A session that was stored but never restored must end too.
        val refresh = grant?.refresh ?: try {
            vault.load()?.takeIf { it.issuer == realm.issuer }?.refreshToken
        } catch (_: VaultUnavailable) {
            null
        }
        grant = null
        erase()
        val confirmed = refresh == null || revoke(refresh)
        synchronized(lock) {
            leaving--
            if (!confirmed) show(SessionState.SignedOut(Notice.SIGN_OUT_UNCONFIRMED))
            return states.value
        }
    }

    private fun erase() {
        try {
            vault.clear()
        } catch (_: VaultUnavailable) {
            // The issuer has revoked or already replaced the token in all callers.
        }
    }

    private fun revoke(refresh: String): Boolean = try {
        val form = Authorization.form("client_id" to realm.clientId, "token" to refresh)
        transport.send(Request("${realm.issuer}/revoke", form = form)).status == 200
    } catch (_: IOException) {
        false
    }

    /** Publish a state unless a sign-out has already decided it. */
    private fun show(next: SessionState): Boolean = synchronized(lock) {
        (leaving == 0).also { if (it) states.value = next }
    }

    private fun tokens(reply: Reply): Tokens {
        if (reply.status >= 500 || reply.status == 429) throw IOException("Issuer unavailable")
        val body = json(reply.body).takeIf { reply.status == 200 } ?: throw Rejected()
        fun opaque(name: String) = (body[name] as? String)?.takeIf(OPAQUE::matches) ?: throw Rejected()
        if (body["token_type"] != "Bearer") throw Rejected()
        return Tokens(opaque("access_token"), opaque("refresh_token"), body["id_token"] as? String)
    }

    private fun json(body: String): Map<String, Any?>? = try {
        JSONObjectUtils.parse(body)
    } catch (_: Exception) {
        null
    }

    /** Runs one operation at a time in the client's scope. Concurrent callers wait for the same result. */
    private inner class Shared<T> {
        private var running: Deferred<T>? = null

        suspend fun run(block: suspend () -> T): T = synchronized(this) {
            running?.takeIf { it.isActive } ?: scope.async { operations.withLock { block() } }.also { running = it }
        }.await()
    }

    public companion object {
        /** The only registered callback. The Android manifest claims its scheme. */
        public const val REDIRECT_URI: String = "io.authika.demo:/callback"

        private val OPAQUE = Regex("[A-Za-z0-9_-]{43}")
    }
}
