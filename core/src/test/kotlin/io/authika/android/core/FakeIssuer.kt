package io.authika.android.core

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

/** In-memory issuer with real signatures, single-use codes and family revocation on token reuse. */
internal class FakeIssuer(private val realm: Realm) : Transport {
    class Grant(val subject: String, var access: String, var refresh: String, var live: Boolean = true) {
        val spent = mutableSetOf<String>()
    }

    private class Code(val challenge: String, val nonce: String)

    val requests = CopyOnWriteArrayList<Request>()
    val grants = CopyOnWriteArrayList<Grant>()
    private val codes = mutableMapOf<String, Code>()
    private var serial = 0
    var key: RSAKey = KEY
    var published: List<RSAKey> = listOf(KEY)
    var subject = "${realm.name.lowercase()}-alice"
    var claims: (JWTClaimsSet.Builder) -> Unit = {}

    /** Runs before a request is handled. Return a reply or throw to simulate an outage. */
    @Volatile var before: (Request) -> Reply? = { null }

    /** Runs after a request took effect. Throw to simulate a lost response. */
    @Volatile var after: (Request) -> Unit = {}

    fun paths() = requests.map { it.url.removePrefix(realm.issuer) }

    private fun opaque() = "t${++serial}".padEnd(43, 'x')

    fun callback(url: String): String {
        val query = query(URI(url).rawQuery)
        check(query["redirect_uri"] == AuthikaClient.REDIRECT_URI && query["client_id"] == realm.clientId)
        check(query["code_challenge_method"] == "S256" && query["response_type"] == "code" && query["scope"] == "openid")
        val code = opaque()
        codes[code] = Code(query.getValue("code_challenge"), query.getValue("nonce"))
        return "${AuthikaClient.REDIRECT_URI}?code=$code&state=${query["state"]}&iss=${realm.issuer.replace(":", "%3A").replace("/", "%2F")}"
    }

    override fun send(request: Request): Reply {
        requests += request
        before(request)?.let { return it }
        val reply = synchronized(this) { handle(request) }
        after(request)
        return reply
    }

    private fun handle(request: Request): Reply = when (request.url.removePrefix(realm.issuer)) {
        "/keys" -> Reply(200, """{"keys":[${published.joinToString { it.toPublicJWK().toJSONString() }}]}""")
        "/token" -> token(query(checkNotNull(request.form)))
        "/userinfo" -> grants.find { it.live && it.access == request.bearer }
            ?.let { Reply(200, """{"sub":"${it.subject}"}""") } ?: Reply(401, "")
        "/revoke" -> {
            val token = query(checkNotNull(request.form)).getValue("token")
            grants.filter { token == it.refresh || token in it.spent }.forEach { it.live = false }
            Reply(200, "")
        }
        else -> Reply(404, "")
    }

    private fun token(form: Map<String, String>): Reply {
        if (form["client_id"] != realm.clientId) return Reply(400, "")
        if (form["grant_type"] == "refresh_token") {
            val token = form.getValue("refresh_token")
            grants.find { token in it.spent }?.live = false
            val grant = grants.find { it.live && it.refresh == token } ?: return Reply(400, "")
            grant.spent += token
            grant.access = opaque()
            grant.refresh = opaque()
            return Reply(200, tokens(grant, null))
        }
        val code = codes.remove(form["code"]) ?: return Reply(400, "")
        val digest = MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray())
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(digest) != code.challenge) return Reply(400, "")
        val grant = Grant(subject, opaque(), opaque()).also { grants += it }
        return Reply(200, tokens(grant, idToken(code.nonce)))
    }

    private fun tokens(grant: Grant, id: String?) =
        """{"token_type":"Bearer","expires_in":120,"access_token":"${grant.access}","refresh_token":"${grant.refresh}"${
            id?.let { ""","id_token":"$it"""" } ?: ""
        }}"""

    private fun idToken(nonce: String): String {
        val now = System.currentTimeMillis()
        val set = JWTClaimsSet.Builder().issuer(realm.issuer).audience(realm.clientId).subject(subject)
            .claim("nonce", nonce).issueTime(Date(now)).expirationTime(Date(now + 120_000)).also(claims).build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(key.keyID).build()
        return SignedJWT(header, set).apply { sign(RSASSASigner(key)) }.serialize()
    }

    companion object {
        val KEY: RSAKey = RSAKeyGenerator(2048).keyID("one").algorithm(JWSAlgorithm.RS256).generate()
        val OTHER: RSAKey = RSAKeyGenerator(2048).keyID("two").algorithm(JWSAlgorithm.RS256).generate()

        fun query(raw: String) = raw.split("&").associate {
            val (name, value) = it.split("=", limit = 2)
            name to URLDecoder.decode(value, "UTF-8")
        }
    }
}

internal class MemoryVault(var stored: StoredSession? = null) : TokenVault {
    @Volatile var broken = false
    val saves = CopyOnWriteArrayList<String>()

    private fun usable() {
        if (broken) throw VaultUnavailable()
    }

    override fun load() = usable().let { stored }

    override fun save(session: StoredSession) {
        usable()
        stored = session
        saves += session.refreshToken
    }

    override fun clear() {
        usable()
        stored = null
    }
}
