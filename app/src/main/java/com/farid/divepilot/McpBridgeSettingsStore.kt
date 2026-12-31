package com.farid.divepilot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Dedicated encrypted settings store for the MCP Bridge.
 * Kept separate from Settings.kt so existing DivePilot settings remain untouched.
 * Bearer tokens are encrypted at rest with AES-256-GCM backed by AndroidKeyStore.
 */
class McpBridgeSettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("divepilot_mcp_bridge", Context.MODE_PRIVATE)

    var endpoint: String
        get() = prefs.getString(KEY_ENDPOINT, "") ?: ""
        set(v) = prefs.edit().putString(KEY_ENDPOINT, v.trim()).apply()

    /** Default OFF per spec: background foreground service runs only when user enables it. */
    var allowBackgroundBridge: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_BG, false)
        set(v) = prefs.edit().putBoolean(KEY_ALLOW_BG, v).apply()

    /** Auto-wake Render server with GET /health before opening WebSocket. */
    var autoWakeServer: Boolean
        get() = prefs.getBoolean(KEY_AUTO_WAKE, true)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_WAKE, v).apply()

    fun saveToken(token: String): Boolean {
        val clean = token.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN_ENC).apply()
            return true
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs.edit().putString(KEY_TOKEN_ENC, blob).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getToken(): String {
        val blob = prefs.getString(KEY_TOKEN_ENC, null) ?: return ""
        return try {
            val parts = blob.split(":", limit = 2)
            if (parts.size != 2) return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun hasToken(): Boolean = getToken().isNotBlank()

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN_ENC).apply()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = try {
            (ks.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (_: java.security.UnrecoverableKeyException) {
            try { ks.deleteEntry(KEYSTORE_ALIAS) } catch (_: Exception) {}
            null
        }
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEYSTORE_ALIAS = "divepilot_mcp_bridge_key"
        private const val KEY_ENDPOINT = "endpoint"
        private const val KEY_TOKEN_ENC = "tokenEnc"
        private const val KEY_ALLOW_BG = "allowBackgroundBridge"
        private const val KEY_AUTO_WAKE = "autoWakeServer"
    }
}
