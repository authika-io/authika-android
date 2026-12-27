package io.authika.android.core

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyOperation
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import java.io.IOException

/**
 * Public signing keys of one issuer, following the shared SDK contract: 60 seconds of caching, at most
 * one lookup every five seconds, and any unusable answer drops all keys.
 */
internal class SigningKeys(
    private val issuer: String,
    private val transport: Transport,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var keys = emptyMap<String, RSAKey>()
    private var fetched: Long? = null
    private var attempted: Long? = null

    /** Return the key, or null when the issuer does not publish it. */
    @Synchronized
    @Throws(IOException::class)
    fun find(kid: String): RSAKey? {
        // The lock is held during the bounded request so that callers share its result.
        val now = nanoTime()
        val fresh = fetched?.let { now - it < LIFETIME } ?: false
        if (fresh) keys[kid]?.let { return it }
        if (attempted?.let { now - it < COOLDOWN } == true) {
            if (fresh) return null
            throw IOException("Issuer unavailable")
        }
        attempted = now
        val reply = transport.send(Request("$issuer/keys"))
        if (reply.status != 200) throw IOException("Issuer unavailable")
        fetched = now
        keys = parse(reply.body)
        return keys[kid]
    }

    /** One key, or two during rollover. Anything unexpected rejects the whole set. */
    private fun parse(body: String): Map<String, RSAKey> {
        val candidates = try {
            JWKSet.parse(body).keys
        } catch (_: Exception) {
            return emptyMap()
        }
        val valid = candidates.filterIsInstance<RSAKey>().filter {
            !it.isPrivate && it.size() in 2048..4096 && !it.keyID.isNullOrBlank() &&
                (it.algorithm == null || it.algorithm == JWSAlgorithm.RS256) &&
                (it.keyUse == null || it.keyUse == KeyUse.SIGNATURE) &&
                (it.keyOperations == null || it.keyOperations == setOf(KeyOperation.VERIFY))
        }.associateBy { it.keyID }
        return if (candidates.size in 1..2 && valid.size == candidates.size) valid else emptyMap()
    }

    private companion object {
        const val LIFETIME = 60_000_000_000L
        const val COOLDOWN = 5_000_000_000L
    }
}
