package io.authika.android.core

/** What survives a restart. The access token never leaves memory. */
public class StoredSession(public val issuer: String, public val subject: String, public val refreshToken: String) {
    override fun toString(): String = "StoredSession(redacted)"
}

/** Platform-protected storage for one realm. Implementations throw only [VaultUnavailable]. */
public interface TokenVault {
    /** Return null when nothing usable is stored, for example after its key was invalidated. */
    public fun load(): StoredSession?

    /** Replace the stored session as a whole. A failure may leave the previous one in place. */
    public fun save(session: StoredSession)

    public fun clear()
}

public class VaultUnavailable : Exception("Token storage unavailable")
