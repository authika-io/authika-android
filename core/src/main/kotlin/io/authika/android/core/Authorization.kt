package io.authika.android.core

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** The issuer or a callback gave an answer that must not create a session. */
internal class Rejected : Exception("Sign-in rejected")

/** One sign-in attempt. It lives in memory only, so a restart makes its callback worthless. */
internal class Authorization(private val realm: Realm) {
    private val state = random()
    private val nonce = random()
    private val verifier = random()

    val url = "${realm.issuer}/authorize?" + form(
        "client_id" to realm.clientId,
        "redirect_uri" to AuthikaClient.REDIRECT_URI,
        "response_type" to "code",
        "scope" to "openid",
        "state" to state,
        "nonce" to nonce,
        "code_challenge_method" to "S256",
        "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))),
    )

    fun accepts(callback: String): Boolean = parameters(callback)?.get("state") == listOf(state)

    /** Validate the callback and return the form that redeems its code. */
    @Throws(Rejected::class)
    fun redeem(callback: String): String {
        val parameters = parameters(callback) ?: throw Rejected()
        if (parameters["state"] != listOf(state) || parameters["iss"] != listOf(realm.issuer) ||
            "error" in parameters
        ) {
            throw Rejected()
        }
        val code = parameters["code"]?.singleOrNull()?.takeIf { it.isNotEmpty() } ?: throw Rejected()
        return form(
            "grant_type" to "authorization_code",
            "client_id" to realm.clientId,
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to AuthikaClient.REDIRECT_URI,
        )
    }

    /** Verify the ID token and return its subject. An [IOException] means the keys were unavailable. */
    @Throws(Rejected::class, IOException::class)
    fun subject(idToken: String, keys: SigningKeys): String {
        try {
            if (idToken.length > 8192) throw Rejected()
            val token = SignedJWT.parse(idToken)
            val header = token.header
            if (header.algorithm != JWSAlgorithm.RS256 || header.type != JOSEObjectType.JWT ||
                header.includedParams != setOf("alg", "kid", "typ") || header.keyID.isNullOrBlank()
            ) {
                throw Rejected()
            }
            val key = keys.find(header.keyID) ?: throw Rejected()
            if (!token.verify(RSASSAVerifier(key.toRSAPublicKey()))) throw Rejected()
            val claims = token.jwtClaimsSet
            val now = System.currentTimeMillis()
            val issued = claims.issueTime.time
            val expires = claims.expirationTime.time
            val subject = claims.subject
            // Phones drift, so allow the skew that the issuer's key retention already covers.
            if (claims.issuer != realm.issuer || claims.audience != listOf(realm.clientId) ||
                claims.getStringClaim("nonce") != nonce || subject.isNullOrBlank() || subject.length > 256 ||
                issued > now + SKEW || expires <= now - SKEW || expires - issued !in 1..LIFETIME
            ) {
                throw Rejected()
            }
            return subject
        } catch (error: IOException) {
            throw error
        } catch (_: Exception) {
            throw Rejected()
        }
    }

    override fun toString() = "Authorization(redacted)"

    internal companion object {
        private const val SKEW = 60_000L
        private const val LIFETIME = 120_000L
        private val entropy = SecureRandom()

        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun random() = encode(ByteArray(32).also(entropy::nextBytes))

        fun form(vararg fields: Pair<String, String>): String =
            fields.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, "UTF-8")}" }

        private fun parameters(callback: String): Map<String, List<String>>? {
            val prefix = AuthikaClient.REDIRECT_URI + "?"
            if (!callback.startsWith(prefix) || callback.length > 2048 || '#' in callback) return null
            return try {
                callback.removePrefix(prefix).split("&").groupBy(
                    { URLDecoder.decode(it.substringBefore("="), "UTF-8") },
                    { URLDecoder.decode(it.substringAfter("=", ""), "UTF-8") },
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
