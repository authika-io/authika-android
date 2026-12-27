package io.authika.android.core

/** The synthetic demo realms. Choose one in trusted app configuration, never from a callback. */
public enum class Realm(private val id: String) {
    EAST("east"),
    WEST("west");

    public val issuer: String get() = "http://127.0.0.1:8081/$id"
    public val clientId: String get() = "$id-native"
}
