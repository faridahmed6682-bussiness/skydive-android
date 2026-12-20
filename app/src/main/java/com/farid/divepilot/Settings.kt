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
            "Gemini 4 Hydrogen (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-4-hydrogen",
            "Free tier (Dec 2026 pricing page)। শক্তিশালী, limit কম হতে পারে।"
        ),
        ModelPreset(
            "Gemini 3.6 Flash (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.6-flash",
            "Free tier (Dec 2026)।"
        ),
        ModelPreset(
            "Gemini 3.1 Flash-Lite (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.1-flash-lite",
            "Free tier (Dec 2026)।"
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
    var liveModel: String
        get() = prefs.getString("liveModel", LiveProtocol.DEFAULT_MODEL) ?: LiveProtocol.DEFAULT_MODEL
        set(v) = prefs.edit().putString("liveModel", v.trim().ifBlank { LiveProtocol.DEFAULT_MODEL }).apply()
    var approveEveryTap: Boolean
        get() = prefs.getBoolean("approveEveryTap", false)
        set(v) = prefs.edit().putBoolean("approveEveryTap", v).apply()

    fun saveApiKey(key: String) = saveEncrypted("apiKeyEnc", key)
    fun saveGeminiKey(key: String) = saveEncrypted("geminiKeyEnc", key)
    fun saveGroqKey(key: String) = saveEncrypted("groqKeyEnc", key)
    fun saveOpenRouterKey(key: String) = saveEncrypted("openRouterKeyEnc", key)
    private fun saveEncrypted(pref: String, key: String) {
        if (key.isBlank()) { prefs.edit().remove(pref).apply(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(key.trim().toByteArray(Charsets.UTF_8))
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString(pref, blob).apply()
    }

    fun apiKey(): String = readEncrypted("apiKeyEnc")
    /** Gemini key for Live: dedicated key, else reuse main key when provider is Gemini. */
    fun geminiKey(): String {
        val dedicated = readEncrypted("geminiKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        return if (baseUrl.contains("generativelanguage.googleapis.com")) apiKey() else ""
    }
    fun hasGeminiKey(): Boolean = geminiKey().isNotBlank()
    fun groqKey(): String {
        val dedicated = readEncrypted("groqKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        return if (baseUrl.contains("api.groq.com")) apiKey() else ""
    }
    fun openRouterKey(): String {
        val dedicated = readEncrypted("openRouterKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        return if (baseUrl.contains("openrouter.ai")) apiKey() else ""
    }
    /** Failover lanes: selected first, then every preset whose key is present. */
    fun lanes(): List<ModelLane> {
        val out = ArrayList<ModelLane>()
        fun add(label: String, base: String, model: String, key: String) {
            if (base.isBlank() || model.isBlank() || key.isBlank()) return
            if (out.any { it.baseUrl == base && it.model == model && it.apiKey == key }) return
            out.add(ModelLane(label, base, model, key))
        }
        add("Selected ($model)", baseUrl, model, apiKey())
        // All verified free Gemini vision models (Dec 2026 pricing page), best first.
        val geminiBase = Presets.all[0].baseUrl
        for ((label, m) in listOf(
            "Gemini 3.5 Flash-Lite" to "gemini-3.5-flash-lite",
            "Gemini 3.8 Flash" to "gemini-3.8-flash",
            "Gemini 4 Hydrogen" to "gemini-4-hydrogen",
            "Gemini 3.6 Flash" to "gemini-3.6-flash",
            "Gemini 3.1 Flash-Lite" to "gemini-3.1-flash-lite",
        )) add(label, geminiBase, m, geminiKey())
        add("Groq Qwen", "https://api.groq.com/openai/v1", "qwen/qwen3.8-27b", groqKey())
        add("OpenRouter Gemma", "https://openrouter.ai/api/v1", "google/gemma-4-31b-it:free", openRouterKey())
        return out
    }
    private fun readEncrypted(pref: String): String {
        val blob = prefs.getString(pref, null) ?: return ""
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
