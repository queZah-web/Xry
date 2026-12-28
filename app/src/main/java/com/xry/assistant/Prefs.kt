package com.xry.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A colour button on the screen of the drawing app. */
class Swatch(val x: Float, val y: Float, val rgb: Int)

/** App settings. The API key is encrypted with a key that never leaves the Android Keystore. */
class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("xry", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString("key", null)?.let { runCatching { decrypt(it) }.getOrNull() }.orEmpty()
        set(value) = prefs.edit().apply { if (value.isBlank()) remove("key") else putString("key", encrypt(value.trim())) }.apply()

    var model: String
        get() = prefs.getString("model", null) ?: DEFAULT_MODEL
        set(value) = prefs.edit().putString("model", value.trim().ifEmpty { DEFAULT_MODEL }).apply()

    /** Colour buttons picked in the app [pkg], as x, y, rgb triples. */
    fun palette(pkg: String): List<Swatch> = prefs.getString("palette:$pkg", null).orEmpty().split(';').mapNotNull { item ->
        item.split(',').takeIf { it.size == 3 }?.let { Swatch(it[0].toFloat(), it[1].toFloat(), it[2].toInt()) }
    }

    fun savePalette(pkg: String, swatches: List<Swatch>) =
        prefs.edit().putString("palette:$pkg", swatches.joinToString(";") { "${it.x},${it.y},${it.rgb}" }).apply()

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
            generateKey()
        }
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, secret()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String {
        val data = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12))
    }

    companion object {
        const val DEFAULT_MODEL = "claude-opus-5-6"
        private const val ALIAS = "xry_api_key"
        private const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
