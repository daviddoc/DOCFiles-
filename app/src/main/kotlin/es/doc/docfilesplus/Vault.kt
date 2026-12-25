package es.doc.docfilesplus

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Guarda la contraseña aleatoria que cifra la configuración de Rclone.
 * La clave que la protege no sale del almacén seguro de Android.
 */
object Vault {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "docfilesplus.config"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun password(context: Context): String {
        val prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
        val iv = prefs.getString("iv", null)
        val data = prefs.getString("data", null)
        if (iv != null && data != null) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, decode(iv)))
            return String(cipher.doFinal(decode(data)), Charsets.UTF_8)
        }

        val password = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        val saved = prefs.edit()
            .putString("iv", encode(cipher.iv))
            .putString("data", encode(encrypted))
            .commit()
        check(saved) { "No se ha podido guardar la clave de cifrado" }
        return password
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String) = Base64.decode(text, Base64.NO_WRAP)
}
