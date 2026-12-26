package today.siteblock.android.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import today.siteblock.core.sync.TokenStore

/**
 * Keeps the nell sync refresh token encrypted with an AndroidKeyStore AES-GCM key (the key never leaves the
 * keystore). The device password itself is never stored. Call off the main thread.
 */
class KeystoreTokenStore(private val file: File) : TokenStore {

    /** The token, or null when there is none or it can't be decrypted (the keystore lost the key: sign in again). */
    override fun load(): String? = try {
        if (!file.exists()) {
            null
        } else {
            val bytes = AtomicFile(file).readFully()
            if (bytes.size <= IV_BYTES) {
                null
            } else {
                val cipher = Cipher.getInstance(TRANSFORM)
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
                String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
            }
        }
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: ProviderException) {
        // Some keystores throw this unchecked; treat it like a lost key rather than crash the blocker's process.
        null
    } catch (e: IOException) {
        null
    }

    /** Encrypts and atomically writes [token]; null deletes it. Throws IOException or GeneralSecurityException. */
    override fun save(token: String?) {
        if (token == null) {
            AtomicFile(file).delete()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(payload)
            atomic.finishWrite(out)
        } catch (e: IOException) {
            atomic.failWrite(out)
            throw e
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "siteblock-sync-token"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
