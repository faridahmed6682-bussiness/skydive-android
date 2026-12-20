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

/**
 * Pure JVM-testable resolver ensuring ANY Gemini API key added by the user
 * (dedicated field, primary field on Gemini preset or AIza... prefix, or bulk pool)
 * automatically powers Gemini Live without forcing duplicate key entry.
 */
object GeminiKeyResolver {
    fun isGeminiKey(key: String): Boolean {
        val k = key.trim()
        return k.startsWith("AIza") || k.startsWith("AQ.")
    }

    fun resolve(
        dedicatedKey: String,
        primaryKey: String,
        baseUrl: String,
        poolKeys: List<String>
    ): String {
        val dedicated = dedicatedKey.trim()
        if (dedicated.isNotBlank()) return dedicated
        val primary = primaryKey.trim()
        if (primary.isNotBlank() && (
                baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) ||
                    isGeminiKey(primary)
                )
        ) return primary
        return poolKeys.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}

/** Pure JVM-testable parser for multi-provider bulk API key uploads. */
object BulkKeyParser {
    data class ParseResult(
        val byProvider: Map<String, List<String>>,
        val unrecognizedCount: Int,
        val duplicateCount: Int
    ) {
        val totalValid: Int get() = byProvider.values.sumOf { it.size }
    }

    fun parse(text: String, defaultProvider: String? = null): ParseResult {
        val seen = LinkedHashMap<String, LinkedHashSet<String>>()
        var unrecognized = 0
        var duplicates = 0
        for (raw in text.split("\n", ",", ";")) {
            val trimmed = raw.trim().trim('"', '\'')
            if (trimmed.isBlank()) continue
            if (trimmed.length < 12) {
                unrecognized++
                continue
            }
            var line = trimmed
            var provider: String? = null
            val colon = line.indexOf(':')
            if (colon in 2..12) {
                val tag = line.substring(0, colon).lowercase().replace("-", "").replace("_", "")
                provider = when (tag) {
                    "gemini", "google" -> "gemini"
                    "groq" -> "groq"
                    "openrouter", "or" -> "openrouter"
                    "sambanova", "samba" -> "sambanova"
                    "nvidia", "nim" -> "nvidia"
                    "zai", "glm", "zhipu" -> "zai"
                    else -> null
                }
                if (provider != null) line = line.substring(colon + 1).trim()
            }
            if (provider == null) {
                provider = when {
                    GeminiKeyResolver.isGeminiKey(line) -> "gemini"
                    line.startsWith("gsk_") -> "groq"
                    line.startsWith("sk-or") -> "openrouter"
                    line.startsWith("nvapi-") -> "nvidia"
                    else -> defaultProvider?.takeIf { it.isNotBlank() }
                }
            }
            if (provider == null || line.length < 12) {
                unrecognized++
                continue
            }
            val bucket = seen.getOrPut(provider) { LinkedHashSet() }
            if (!bucket.add(line)) duplicates++
        }
        return ParseResult(
            byProvider = seen.mapValues { it.value.toList() },
            unrecognizedCount = unrecognized,
            duplicateCount = duplicates
        )
    }

    /** Formats parsed keys with explicit provider prefixes so Settings.importKeysBulk routes them accurately. */
    fun prepareForImport(text: String, defaultProvider: String?): String =
        parse(text, defaultProvider).byProvider.entries.flatMap { (provider, keys) ->
            keys.map { "$provider:$it" }
        }.joinToString("\n")
}

object Presets {
    val all = listOf(
        ModelPreset(
            "Gemini Flash-Lite (free, best)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.5-flash-lite",
            "Google AI Studio থেকে AIza/AQ key দিন। দিনে ~500 action + Live।"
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
            "Free tier; জটিল কাজের জন্য শক্তিশালী।"
        ),
        ModelPreset(
            "Gemini 3.6 Flash (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.6-flash",
            "দ্রুত ভিশন + অ্যাকশন free tier।"
        ),
        ModelPreset(
            "Gemini 3.1 Flash-Lite (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.1-flash-lite",
            "হালকা ও দ্রুত free tier।"
        ),
        ModelPreset(
            "Groq Cloud • Qwen 3.8 27B (vision, fast)",
            "https://api.groq.com/openai/v1",
            "qwen/qwen3.8-27b",
            "console.groq.com থেকে gsk_ key — অতি দ্রুত LPU ভিশন।"
        ),
        ModelPreset(
            "Groq Cloud • Llama 4 Maverick (vision)",
            "https://api.groq.com/openai/v1",
            "meta-llama/llama-4-maverick-17b-128e-instruct",
            "Groq Cloud LPU-তে Meta Llama 4 Maverick মাল্টিমোডাল।"
        ),
        ModelPreset(
            "Groq Cloud • Llama 4 Scout (fast vision)",
            "https://api.groq.com/openai/v1",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "Groq Cloud-এ হালকা ও দ্রুত Llama 4 Scout ভিশন।"
        ),
        ModelPreset(
            "OpenRouter • Auto Free Router (vision)",
            "https://openrouter.ai/api/v1",
            "openrouter/free",
            "openrouter.ai থেকে sk-or key — সেরা available :free মডেল অটো বাছে।"
        ),
        ModelPreset(
            "OpenRouter • Gemma 4 31B (free, vision)",
            "https://openrouter.ai/api/v1",
            "google/gemma-4-31b-it:free",
            "OpenRouter-এ শক্তিশালী Gemma 4 31B ভিশন (:free)।"
        ),
        ModelPreset(
            "OpenRouter • Gemma 4 26B A4B (free, fast)",
            "https://openrouter.ai/api/v1",
            "google/gemma-4-26b-a4b-it:free",
            "OpenRouter-এ দ্রুত MoE Gemma 4 26B ভিশন (:free)।"
        ),
        ModelPreset(
            "OpenRouter • Nemotron 3.5 VL (free)",
            "https://openrouter.ai/api/v1",
            "nvidia/nemotron-3.5-super-vl:free",
            "NVIDIA Nemotron 3.5 Super VL GUI/স্ক্রিনশট (:free)।"
        ),
        ModelPreset("SambaNova Gemma (free)", "https://api.sambanova.ai/v1",
            "gemma-4-31B-it", "Free tier, দিনে ~20/model।"),
        ModelPreset("NVIDIA Nemotron VL (free)", "https://integrate.api.nvidia.com/v1",
            "nvidia/nemotron-3.5-super-vl-120b-a12b", "build.nvidia.com free catalog।"),
        ModelPreset("Z.ai GLM Vision (free)", "https://api.z.ai/api/paas/v4",
            "glm-4.6v-flash", "GLM Flash free।"),
        ModelPreset("Open-AutoGLM (AutoGLM-Phone-9B)", "",
            "autoglm-phone-9b", "নিজের Open-AutoGLM / vLLM endpoint URL বসান।"),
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
    var githubRepo: String
        get() = prefs.getString("githubRepo", "") ?: ""
        set(v) = prefs.edit().putString("githubRepo", v.trim()).apply()
    fun saveGithubToken(t: String) { saveEncrypted("githubTokenEnc", t) }
    fun githubToken(): String = readEncrypted("githubTokenEnc")
    fun hasGithubToken(): Boolean = githubToken().isNotBlank()
    var showBubble: Boolean
        get() = prefs.getBoolean("showBubble", false)
        set(v) = prefs.edit().putBoolean("showBubble", v).apply()
    var showCursorBar: Boolean
        get() = prefs.getBoolean("showCursorBar", false)
        set(v) = prefs.edit().putBoolean("showCursorBar", v).apply()
    var approveEveryTap: Boolean
        get() = prefs.getBoolean("approveEveryTap", false)
        set(v) = prefs.edit().putBoolean("approveEveryTap", v).apply()
    var onboardingDone: Boolean
        get() = prefs.getBoolean("onboardingDone", false)
        set(v) = prefs.edit().putBoolean("onboardingDone", v).apply()
    var omniParserUrl: String
        get() = prefs.getString("omniParserUrl", "") ?: ""
        set(v) = prefs.edit().putString("omniParserUrl", v.trim()).apply()
    var debugOverlay: Boolean
        get() = prefs.getBoolean("debugOverlayV2", false)
        set(v) = prefs.edit().putBoolean("debugOverlayV2", v).apply()
    var ocrFallbackEnabled: Boolean
        get() = prefs.getBoolean("ocrFallbackEnabled", true)
        set(v) = prefs.edit().putBoolean("ocrFallbackEnabled", v).apply()
    var macrosEnabled: Boolean
        get() = prefs.getBoolean("macrosEnabled", true)
        set(v) = prefs.edit().putBoolean("macrosEnabled", v).apply()
    var tokenSaverEnabled: Boolean
        get() = prefs.getBoolean("tokenSaverEnabled", true)
        set(v) = prefs.edit().putBoolean("tokenSaverEnabled", v).apply()
    var groundingEnabled: Boolean
        get() = prefs.getBoolean("groundingEnabled", false)
        set(v) = prefs.edit().putBoolean("groundingEnabled", v).apply()
    var groundingBaseUrl: String
        get() = prefs.getString("groundingBaseUrl", "") ?: ""
        set(v) = prefs.edit().putString("groundingBaseUrl", v.trim()).apply()
    var groundingModel: String
        get() = prefs.getString("groundingModel", "UI-TARS-1.5-7B") ?: "UI-TARS-1.5-7B"
        set(v) = prefs.edit().putString("groundingModel", v.trim()).apply()
    fun saveGroundingKey(key: String) { saveEncrypted("groundingKeyEnc", key) }
    fun groundingKey(): String = readEncrypted("groundingKeyEnc").ifBlank { apiKey() }
    fun hasGroundingKey(): Boolean = readEncrypted("groundingKeyEnc").isNotBlank()

    fun saveApiKey(key: String) { saveEncrypted("apiKeyEnc", key) }
    fun saveGeminiKey(key: String) { saveEncrypted("geminiKeyEnc", key) }
    fun saveGroqKey(key: String) { saveEncrypted("groqKeyEnc", key) }
    fun saveOpenRouterKey(key: String) { saveEncrypted("openRouterKeyEnc", key) }
    private fun saveEncrypted(pref: String, key: String): Boolean {
        if (key.isBlank()) { prefs.edit().remove(pref).apply(); return true }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val ct = cipher.doFinal(key.trim().toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs.edit().putString(pref, blob).apply()
            true
        } catch (e: Exception) {
            android.util.Log.w("DivePilot", "Keystore encryption failed for $pref", e)
            false
        }
    }

    fun apiKey(): String = readEncrypted("apiKeyEnc")
    /**
     * Gemini key for Live & Vision: dedicated key, else primary key when provider is Gemini
     * or starts with "AIza", else first Gemini key from the encrypted bulk key pool.
     */
    fun geminiKey(): String {
        val storedPool = readEncrypted("pool_geminiEnc")
            .split("\n").map { it.trim() }.filter { it.isNotBlank() }
        return GeminiKeyResolver.resolve(
            dedicatedKey = readEncrypted("geminiKeyEnc"),
            primaryKey = apiKey(),
            baseUrl = baseUrl,
            poolKeys = storedPool
        )
    }
    fun hasGeminiKey(): Boolean = geminiKey().isNotBlank()
    fun groqKey(): String {
        val dedicated = readEncrypted("groqKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        if (baseUrl.contains("api.groq.com")) {
            val primary = apiKey()
            if (primary.isNotBlank()) return primary
        }
        return readEncrypted("pool_groqEnc").lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
    }
    fun openRouterKey(): String {
        val dedicated = readEncrypted("openRouterKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        if (baseUrl.contains("openrouter.ai")) {
            val primary = apiKey()
            if (primary.isNotBlank()) return primary
        }
        return readEncrypted("pool_openrouterEnc").lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
    }
    // ---- Key pools (bulk upload): many keys per provider, encrypted ----
    fun keyPool(provider: String): List<String> {
        val stored = readEncrypted("pool_${provider}Enc")
            .split("\n").map { it.trim() }.filter { it.isNotBlank() }
        val single = when (provider) {
            "gemini" -> listOfNotNull(geminiKey().takeIf { it.isNotBlank() })
            "groq" -> listOfNotNull(groqKey().takeIf { it.isNotBlank() })
            "openrouter" -> listOfNotNull(openRouterKey().takeIf { it.isNotBlank() })
            else -> emptyList()
        }
        return (stored + single).distinct()
    }

    fun poolCounts(): Map<String, Int> =
        listOf("gemini", "groq", "openrouter", "sambanova", "nvidia", "zai")
            .associateWith { keyPool(it).size }.filterValues { it > 0 }

    /**
     * Bulk import: one key per line. Optional "provider:key" prefix
     * (gemini/groq/openrouter/sambanova/nvidia/zai); otherwise auto-detect
     * by prefix (AIza/AQ.=Gemini, gsk_=Groq, sk-or=OpenRouter, nvapi=NVIDIA).
     * Returns imported count per provider. Keys never logged/shown.
     */
    fun importKeysBulk(text: String): Map<String, Int> {
        val parsed = BulkKeyParser.parse(text)
        val counts = HashMap<String, Int>()
        for ((provider, keys) in parsed.byProvider) {
            if (keys.isEmpty()) continue
            val merged = (keyPool(provider) + keys).distinct()
            if (saveEncrypted("pool_${provider}Enc", merged.joinToString("\n"))) {
                counts[provider] = keys.size
            }
        }
        return counts
    }

    fun clearKeyPools() {
        for (provider in listOf("gemini", "groq", "openrouter", "sambanova", "nvidia", "zai")) {
            prefs.edit().remove("pool_${provider}Enc").apply()
        }
    }

    /**
     * Failover lanes across providers × models × keys: selected first, then
     * best free vision models of every provider with keys. A failing
     * provider/model/key cools down and the next lane continues the task.
     */
    fun lanes(): List<ModelLane> {
        val out = ArrayList<ModelLane>()
        fun add(label: String, base: String, model: String, key: String) {
            if (base.isBlank() || model.isBlank() || key.isBlank()) return
            if (out.any { it.baseUrl == base && it.model == model && it.apiKey == key }) return
            out.add(ModelLane(label, base, model, key))
        }
        val primaryOrGemini = apiKey().ifBlank {
            if (baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)) geminiKey() else ""
        }
        add("Selected ($model)", baseUrl, model, primaryOrGemini)
        val catalog: List<Triple<String, String, List<Pair<String, String>>>> = listOf(
            Triple("gemini", "https://generativelanguage.googleapis.com/v1beta/openai", listOf(
                "Gemini 3.5 Flash-Lite" to "gemini-3.5-flash-lite",
                "Gemini 3.8 Flash" to "gemini-3.8-flash",
                "Gemini 4 Hydrogen" to "gemini-4-hydrogen",
                "Gemini 3.6 Flash" to "gemini-3.6-flash",
                "Gemini 3.1 Flash-Lite" to "gemini-3.1-flash-lite"
            )),
            Triple("groq", "https://api.groq.com/openai/v1", listOf(
                "Groq Cloud Qwen 3.8" to "qwen/qwen3.8-27b",
                "Groq Cloud Llama 4 Maverick" to "meta-llama/llama-4-maverick-17b-128e-instruct",
                "Groq Cloud Llama 4 Scout" to "meta-llama/llama-4-scout-17b-16e-instruct"
            )),
            Triple("openrouter", "https://openrouter.ai/api/v1", listOf(
                "OpenRouter Free Auto" to "openrouter/free",
                "OpenRouter Gemma 4 31B" to "google/gemma-4-31b-it:free",
                "OpenRouter Gemma 4 26B" to "google/gemma-4-26b-a4b-it:free",
                "OpenRouter Nemotron VL" to "nvidia/nemotron-3.5-super-vl:free"
            )),
            Triple("sambanova", "https://api.sambanova.ai/v1", listOf(
                "SambaNova Gemma4" to "gemma-4-31B-it"
            )),
            Triple("nvidia", "https://integrate.api.nvidia.com/v1", listOf(
                "NVIDIA Nemotron VL" to "nvidia/nemotron-3.5-super-vl-120b-a12b"
            )),
            Triple("zai", "https://api.z.ai/api/paas/v4", listOf(
                "Z.ai GLM-4.6V Flash" to "glm-4.6v-flash"
            ))
        )
        for ((provider, base, models) in catalog) {
            val keys = keyPool(provider)
            for ((label, m) in models) {
                for ((i, key) in keys.withIndex()) {
                    add(if (keys.size > 1) "$label #${i + 1}" else label, base, m, key)
                }
            }
        }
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
