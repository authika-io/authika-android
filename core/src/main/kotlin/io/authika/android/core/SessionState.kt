package io.authika.android.core

/** What a user interface shows. No value here contains a credential. */
public sealed interface SessionState {
    /** [AuthikaClient.restore] has not finished yet. */
    public data object Loading : SessionState

    public data class SignedOut(val notice: Notice? = null) : SessionState

    public data object SigningIn : SessionState

    /** [remembered] is false when the session ends with the process because storage is unavailable. */
    public data class SignedIn(val subject: String, val remembered: Boolean) : SessionState

    /** A stored session exists but the issuer cannot be reached. Call [AuthikaClient.restore] to retry. */
    public data object Unreachable : SessionState
}

/** Why the user is signed out, when there is something to tell them. */
public enum class Notice {
    CANCELLED,
    TIMED_OUT,
    REJECTED,
    NO_BROWSER,
    ISSUER_UNAVAILABLE,
    STORAGE_UNAVAILABLE,
    SESSION_ENDED,

    /** Local credentials are gone, but the issuer did not confirm the revocation. */
    SIGN_OUT_UNCONFIRMED,
}

public enum class SessionCheck {
    ACTIVE,
    ENDED,

    /** The issuer could not answer. The session is kept. */
    UNKNOWN,
}
