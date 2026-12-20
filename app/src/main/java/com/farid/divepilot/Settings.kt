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

data class ModelPreset(val name: String, val baseUrl: String, val model: String, val note: String)

object Presets {
    val all = listOf(
        ModelPreset(
            "Gemini Flash-Lite (free, best)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.5-flash-lite",
            "Google AI Studio থেকে free key নিন। দিনে ~500 action।"
        ),
        ModelPreset(
            "Gemini Flash (hard screen)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.8-flash",
            "কঠিন screen-এর জন্য; free limit কম (~20/day)।"
        ),
        ModelPreset(
            "Groq Qwen Vision (free, fast)",
            "https://api.groq.com/openai/v1",
            "qwen/qwen3.8-27b",
            "console.groq.com থেকে free key। দ্রুত, limit কম।"
        ),
        ModelPreset(
            "OpenRouter Gemma (free)",
            "https://openrouter.ai/api/v1",
            "google/gemma-4-31b-it:free",
            "openrouter.ai থেকে free key। দিনে ~50 action।"
        ),
        ModelPreset("Custom (OpenAI-compatible)", "", "", "নিজের base URL + model বসান।")
    )
}

/** API key stored AES-GCM encrypted with an Android Keystore key; never leaves the phone except to the chosen provider. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("divepilot", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("baseUrl", Presets.all[0].baseUrl) ?: Presets.all[0].baseUrl
        set(v) = prefs.edit().putString("baseUrl", v.trim()).apply()
    var model: String
        get() = prefs.getString("model", Presets.all[0].model) ?: Presets.all[0].model
        set(v) = prefs.edit().putString("model", v.trim()).apply()
    var presetIndex: Int
        get() = prefs.getInt("preset", 0)
        set(v) = prefs.edit().putInt("preset", v).apply()
    var voiceLang: String
        get() = prefs.getString("voiceLang", "bn-BD") ?: "bn-BD"
        set(v) = prefs.edit().putString("voiceLang", v).apply()
    var maxSteps: Int
        get() = prefs.getInt("maxSteps", 25)
        set(v) = prefs.edit().putInt("maxSteps", v.coerceIn(1, 60)).apply()
    var approveEveryTap: Boolean
        get() = prefs.getBoolean("approveEveryTap", false)
        set(v) = prefs.edit().putBoolean("approveEveryTap", v).apply()

    fun saveApiKey(key: String) {
        if (key.isBlank()) { prefs.edit().remove("apiKeyEnc").apply(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(key.trim().toByteArray(Charsets.UTF_8))
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString("apiKeyEnc", blob).apply()
    }

    fun apiKey(): String {
        val blob = prefs.getString("apiKeyEnc", null) ?: return ""
        return try {
            val (ivB64, ctB64) = blob.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }

    fun hasApiKey(): Boolean = apiKey().isNotBlank()

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("divepilot_key", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                "divepilot_key",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return gen.generateKey()
    }
}
