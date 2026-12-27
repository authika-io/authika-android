package io.authika.android

import android.content.Context
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.authika.android.core.Realm
import io.authika.android.core.StoredSession
import io.authika.android.core.TokenVault
import io.authika.android.core.VaultUnavailable
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps one realm's refresh token encrypted with a key that never leaves the Android Keystore.
 *
 * The file is excluded from backups and the key cannot be exported, so a copy is useless on another
 * device. Clearing deletes both.
 */
public class KeystoreVault(context: Context, private val realm: Realm) : TokenVault {
    private val context = context.applicationContext
    private val alias = "authika.${realm.name}"
    private val file by lazy { AtomicFile(File(File(this.context.noBackupFilesDir, "authika"), realm.name)) }
    private val keystore by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }

    override fun load(): StoredSession? = guarded {
        if (!file.baseFile.exists()) return@guarded null
        val content = file.readFully()
        try {
            val key = keystore.getKey(alias, null) as SecretKey?
            if (key == null || content.size <= IV_BYTES) {
                erase()
                return@guarded null
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, content, 0, IV_BYTES))
            cipher.updateAAD(realm.issuer.toByteArray())
            val clear = cipher.doFinal(content, IV_BYTES, content.size - IV_BYTES)
            val json = JSONObject(String(clear, Charsets.UTF_8))
            StoredSession(realm.issuer, json.getString("subject"), json.getString("refresh"))
        } catch (error: Exception) {
            // Altered content or an invalidated key never becomes readable again.
            if (error !is AEADBadTagException && error !is InvalidKeyException && error !is JSONException) throw error
            erase()
            null
        }
    }

    override fun save(session: StoredSession): Unit = guarded {
        require(session.issuer == realm.issuer)
        val clear = JSONObject().put("subject", session.subject).put("refresh", session.refreshToken).toString()
        val content = try {
            encrypt(clear)
        } catch (_: Exception) {
            // Recover once from a damaged or invalidated key.
            keystore.deleteEntry(alias)
            encrypt(clear)
        }
        file.baseFile.parentFile?.mkdirs()
        val stream = file.startWrite()
        try {
            stream.write(content)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        file.finishWrite(stream)
    }

    override fun clear(): Unit = guarded { erase() }

    private fun erase() {
        file.delete()
        // Either deletion alone makes the token unreadable.
        keystore.deleteEntry(alias)
    }

    private fun encrypt(clear: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystore.getKey(alias, null) as SecretKey? ?: generate())
        cipher.updateAAD(realm.issuer.toByteArray())
        return cipher.iv + cipher.doFinal(clear.toByteArray(Charsets.UTF_8))
    }

    private fun generate(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }

    /** Platform errors can describe keys and paths, so callers only learn that storage failed. */
    private fun <T> guarded(block: () -> T): T = synchronized(LOCK) {
        try {
            // Before the first unlock the file looks missing although it exists.
            if (!context.getSystemService(UserManager::class.java).isUserUnlocked) throw VaultUnavailable()
            block()
        } catch (_: Exception) {
            throw VaultUnavailable()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val LOCK = Any()
    }
}
