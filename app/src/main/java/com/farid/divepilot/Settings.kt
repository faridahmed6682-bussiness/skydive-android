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
        for (raw in text.split(Regex("\\r?\\n|[,;\\t]"))) {
            val trimmed = raw.trim().trim('"', '\'')
            if (trimmed.isBlank()) continue
            if (trimmed.length < 12) {
                unrecognized++
                continue
            }
            var line = trimmed
            var provider: String? = null
            val colon = line.indexOf(':')
            if (colon in 2..16) {
                val tag = line.substring(0, colon).lowercase().replace("-", "").replace("_", "")
                provider = when (tag) {
                    "gemini", "google" -> "gemini"
                    "groq" -> "groq"
                    "openrouter", "or" -> "openrouter"
                    "sambanova", "samba" -> "sambanova"
                    "nvidia", "nim" -> "nvidia"
                    "zai", "glm", "zhipu" -> "zai"
                    else -> FreeProviders.ids.firstOrNull { it.replace("-", "") == tag }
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

/** Pure JVM-testable routing for single/primary API keys entered against a provider URL. */
object ProviderKeyRouter {
    fun matchProvider(baseUrl: String): FreeProvider? = FreeProviders.all.firstOrNull {
        val host = try { java.net.URI(it.baseUrl).host } catch (_: Exception) { null }
        host != null && baseUrl.contains(host, ignoreCase = true)
    }

    /** Returns the canonical FreeProviders id for saving a key, or null for custom/keyless endpoints. */
    fun resolveProviderId(baseUrl: String, key: String): String? {
        val trimmed = key.trim()
        return when {
            GeminiKeyResolver.isGeminiKey(trimmed) -> "gemini"
            trimmed.startsWith("gsk_") -> "groq"
            trimmed.startsWith("sk-or") -> "openrouter"
            trimmed.startsWith("nvapi-") -> "nvidia"
            else -> matchProvider(baseUrl)?.takeIf { !it.keyless }?.id
        }
    }

    /** Resolves the effective bearer key when testing or running the selected model URL. */
    fun resolveTestKey(
        matched: FreeProvider?,
        genericApiKey: String,
        providerPool: List<String>
    ): String = when {
        matched == null -> genericApiKey.trim()
        matched.keyless -> if (matched.id == "pollinations") "" else "divepilot-free"
        else -> providerPool.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}

/**
 * Pure JVM-testable selector splitting available lanes into:
 * - Planner Tier: strongest reasoning/vision models (planning, stuck recovery, done verification)
 * - Worker Tier: fast vision models (routine tap/type/scroll steps)
 * When [strictVision] is true, text-only lanes are never chosen for vision steps.
 */
object TierLaneSelector {
    fun isGeminiDirect(baseUrl: String): Boolean =
        baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)

    fun plannerStrengthRank(model: String): Int {
        val m = model.lowercase()
        return when {
            "helium" in m -> 0
            "gemini-4" in m -> 1
            "pro" in m || "120b" in m -> 2
            "gemini-3.8" in m -> 3
            "gemini-3-flash" in m -> 4
            "gemini-3.6" in m -> 5
            "robotics-er" in m -> 6
            "maverick" in m || "super-vl" in m || "glm-4.6v" in m -> 7
            "gemini-3.5-flash-lite" in m -> 8
            "gemini-3.1-flash-lite" in m -> 9
            "gemini-2.5-flash-lite" in m -> 10
            "gemma-4-31b" in m || "31b" in m -> 11
            "gemma-4-26b" in m || "26b" in m -> 12
            "qwen3.8" in m || "scout" in m || "autoglm" in m -> 13
            "flash-lite" in m -> 14
            else -> 15
        }
    }

    fun workerSpeedRank(model: String): Int {
        val m = model.lowercase()
        return when {
            "flash-lite" in m || "scout" in m || "26b" in m -> 0
            "gemini-3.6" in m || "qwen3.8" in m || "glm-4.6v" in m || "gemini-3-flash" in m || "flash" in m -> 1
            "gemini-3.8" in m || "maverick" in m || "31b" in m -> 2
            "helium" in m || "gemini-4" in m || "robotics-er" in m || "120b" in m || "pro" in m -> 3
            else -> 4
        }
    }

    fun isPaidOpenRouter(baseUrl: String, model: String): Boolean {
        val m = model.trim()
        return baseUrl.contains("openrouter.ai", ignoreCase = true) &&
            !m.endsWith(":free", ignoreCase = true) &&
            !m.equals("openrouter/free", ignoreCase = true)
    }

    fun selectPlannerLanes(
        allLanes: List<ModelLane>,
        preferredModel: String = "",
        strictVision: Boolean = true
    ): List<ModelLane> {
        val pool = if (strictVision) allLanes.filter { it.vision }.ifEmpty { allLanes } else allLanes
        val pref = preferredModel.trim().lowercase()
        return pool.sortedWith(
            compareBy<ModelLane> { if (pref.isNotEmpty() && it.model.lowercase() == pref) 0 else 1 }
                .thenBy { if (it.vision) 0 else 1 }
                .thenBy { if (it.priority >= 200) 1 else 0 }
                .thenBy {
                    when {
                        isGeminiDirect(it.baseUrl) -> 0
                        isPaidOpenRouter(it.baseUrl, it.model) -> 1
                        else -> 2
                    }
                }
                .thenBy { plannerStrengthRank(it.model) }
                .thenBy { it.priority }
        )
    }

    /**
     * Google AI Studio free-tier Gemma 4 26B/31B offer 14.4K RPD each but only 16K TPM.
     * Kept as metadata helper; routing places strongest Gemini models first and weaker models after.
     */
    fun isLowTpmModel(model: String, baseUrl: String = ""): Boolean {
        val m = model.lowercase()
        val geminiDirect = baseUrl.isBlank() || isGeminiDirect(baseUrl)
        return geminiDirect && "gemma-4" in m
    }

    /** True for ultra-fast Groq Cloud LPU lanes (~0.3–0.8s on compact Accessibility Tree prompts). */
    fun isFastGroqLane(baseUrl: String): Boolean =
        baseUrl.contains("api.groq.com", ignoreCase = true)

    /**
     * Best speed + accuracy balance for compact Accessibility Tree-only clicks:
     * Gemini 3.5 Flash-Lite leads (~0.5–1.0s, 250K TPM, accurate ID selection),
     * followed by Flash/stronger Gemini, then Gemma 4 and Groq fallbacks.
     */
    fun fastAccurateWorkerRank(model: String): Int {
        val m = model.lowercase()
        return when {
            "gemini-3.5-flash-lite" in m -> 0
            "gemini-3.8" in m -> 1
            "gemini-3.6" in m -> 2
            "gemini-3-flash" in m -> 3
            "gemini-3.1-flash-lite" in m -> 4
            "gemini-4" in m -> 5
            "helium" in m -> 6
            "robotics-er" in m -> 7
            "gemini-2.5-flash-lite" in m -> 8
            "gemma-4-31b" in m -> 9
            "gemma-4-26b" in m -> 10
            "qwen3.8" in m -> 11
            "scout" in m -> 12
            "maverick" in m -> 13
            "flash-lite" in m -> 14
            else -> 15
        }
    }

    /** Ultra-fast ranking when Groq LPU & funded OpenRouter Flash/Lite are preferred on tiny text-only trees. */
    fun fastTextSpeedRank(lane: ModelLane): Int {
        val m = lane.model.lowercase()
        return when {
            isFastGroqLane(lane.baseUrl) && ("qwen3" in m || "scout" in m) -> 0
            "gemini-3.5-flash-lite" in m -> 1
            isFastGroqLane(lane.baseUrl) -> 2
            isPaidOpenRouter(lane.baseUrl, lane.model) && ("flash-lite" in m || "flash" in m || "scout" in m) -> 3
            else -> 4 + fastAccurateWorkerRank(lane.model)
        }
    }

    /**
     * Best speed + accuracy balance for routine Free-API Vision screenshot steps:
     * keeps fast high-quota Flash-Lite/Flash vision models ahead of slow/low-RPD flagship models
     * (Helium, Gemini 4, Pro, 120B) which stay reserved for Planner & stuck/retry recovery.
     */
    fun fastVisionWorkerRank(model: String): Int {
        val m = model.lowercase()
        return when {
            "gemini-3.5-flash-lite" in m -> 0
            "gemini-3.6-flash" in m -> 1
            "gemini-3.1-flash-lite" in m -> 2
            "gemini-2.5-flash-lite" in m -> 3
            "gemini-2.5-flash" in m -> 4
            "gemini-3.8" in m -> 5
            "gemini-3-flash" in m -> 6
            "qwen3.8" in m || "scout" in m -> 7
            "gemini-4" in m -> 8
            "helium" in m -> 9
            "robotics-er" in m -> 10
            "maverick" in m || "glm-4.6v" in m -> 11
            "gemma-4-26b" in m -> 12
            "gemma-4-31b" in m -> 13
            "flash-lite" in m -> 14
            else -> 15
        }
    }

    fun selectWorkerLanes(
        allLanes: List<ModelLane>,
        preferredModel: String = "",
        requireVision: Boolean = false,
        strictVision: Boolean = true,
        hasImage: Boolean = requireVision,
        estimatedChars: Int = 0,
        preferFastGroqForText: Boolean = false,
        preferFastSpeed: Boolean = false
    ): List<ModelLane> {
        val pool = if (requireVision && strictVision) {
            allLanes.filter { it.vision }.ifEmpty { allLanes }
        } else allLanes
        val pref = preferredModel.trim().lowercase()
        val heavyPayload = hasImage || estimatedChars > 10_000
        val useGroqFastText = preferFastGroqForText && !heavyPayload && !requireVision
        val useFastVision = preferFastSpeed && hasImage
        return pool.sortedWith(
            compareBy<ModelLane> { if (pref.isNotEmpty() && it.model.lowercase() == pref) 0 else 1 }
                .thenBy { if (requireVision && !it.vision) 1 else 0 }
                .thenBy { if (it.priority >= 200) 1 else 0 }
                .thenBy {
                    if (useGroqFastText) {
                        when {
                            isFastGroqLane(it.baseUrl) || isGeminiDirect(it.baseUrl) || isPaidOpenRouter(it.baseUrl, it.model) -> 0
                            else -> 1
                        }
                    } else if (useFastVision) {
                        when {
                            isGeminiDirect(it.baseUrl) || isPaidOpenRouter(it.baseUrl, it.model) -> 0
                            isFastGroqLane(it.baseUrl) -> 1
                            else -> 2
                        }
                    } else {
                        when {
                            isGeminiDirect(it.baseUrl) -> 0
                            isPaidOpenRouter(it.baseUrl, it.model) -> 1
                            else -> 2
                        }
                    }
                }
                .thenBy {
                    when {
                        useFastVision -> fastVisionWorkerRank(it.model)
                        heavyPayload -> plannerStrengthRank(it.model)
                        useGroqFastText -> fastTextSpeedRank(it)
                        else -> fastAccurateWorkerRank(it.model)
                    }
                }
                .thenBy { it.priority }
        )
    }
}

/** One free provider lane family. vision=false lanes never receive screenshots. */
data class FreeProvider(
    val id: String, val label: String, val baseUrl: String,
    val models: List<Pair<String, String>>, val priority: Int,
    val vision: Boolean = false, val keyless: Boolean = false, val caution: Boolean = false,
    val visionModels: Set<String> = emptySet()
)

/**
 * All Website Builder free lanes + Gemini/Groq/OpenRouter/NVIDIA.
 * Keys are NEVER in the APK: keyed lanes run only with keys the user
 * bulk-imports in-app (Keystore-encrypted); keyless lanes need no key.
 * Caution (may train on prompts) lanes sort last via priority.
 */
object FreeProviders {
    val all = listOf(
        FreeProvider("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", listOf(
            "Gemini Helium" to "gemini-helium",
            "Gemini 4 Hydrogen" to "gemini-4-hydrogen",
            "Gemini 3.8 Flash" to "gemini-3.8-flash",
            "Gemini 3 Flash" to "gemini-3-flash-preview",
            "Gemini 3.6 Flash" to "gemini-3.6-flash",
            "Gemini Robotics ER 2" to "gemini-robotics-er-2-preview",
            "Gemini 3.5 Flash-Lite" to "gemini-3.5-flash-lite",
            "Gemini 3.1 Flash-Lite" to "gemini-3.1-flash-lite",
            "Gemini 2.5 Flash-Lite" to "gemini-2.5-flash-lite",
            "Gemma 4 31B (14.4K/day)" to "gemma-4-31b-it",
            "Gemma 4 26B A4B (14.4K/day)" to "gemma-4-26b-a4b-it"), 5, vision = true, visionModels = setOf(
                "gemini-helium", "gemini-4-hydrogen", "gemini-3.8-flash",
                "gemini-3-flash-preview", "gemini-3.6-flash", "gemini-robotics-er-2-preview",
                "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-2.5-flash-lite",
                "gemma-4-31b-it", "gemma-4-26b-a4b-it"
            )),
        FreeProvider("zai", "Z.ai GLM", "https://api.z.ai/api/paas/v4", listOf(
            "Z.ai GLM-4.7 Flash" to "glm-4.7-flash",
            "Z.ai GLM-4.5 Flash" to "glm-4.5-flash",
            "Z.ai GLM-4.6V Flash" to "glm-4.6v-flash"), 10, vision = true, visionModels = setOf("glm-4.6v-flash")),
        FreeProvider("groq", "Groq Cloud", "https://api.groq.com/openai/v1", listOf(
            "Groq Cloud Qwen 3.8" to "qwen/qwen3.8-27b",
            "Groq Cloud Llama 4 Maverick" to "meta-llama/llama-4-maverick-17b-128e-instruct",
            "Groq Cloud Llama 4 Scout" to "meta-llama/llama-4-scout-17b-16e-instruct"), 15, vision = true, visionModels = setOf("qwen/qwen3.8-27b","meta-llama/llama-4-maverick-17b-128e-instruct","meta-llama/llama-4-scout-17b-16e-instruct")),
        FreeProvider("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", listOf(
            "OpenRouter Free Auto" to "openrouter/free",
            "OpenRouter Gemma 4 31B" to "google/gemma-4-31b-it:free",
            "OpenRouter Gemma 4 26B" to "google/gemma-4-26b-a4b-it:free",
            "OpenRouter Nemotron VL" to "nvidia/nemotron-3.5-super-vl:free"), 18, vision = true, visionModels = setOf(
                "google/gemma-4-31b-it:free","google/gemma-4-26b-a4b-it:free","nvidia/nemotron-3.5-super-vl:free",
                "google/gemini-2.5-flash","google/gemini-2.5-flash-lite","qwen/qwen2.5-vl-72b-instruct","meta-llama/llama-4-scout"
            )),
        FreeProvider("freeai", "FreeAI", "https://www.freeai.com/api/v1", listOf(
            "FreeAI Nemotron Lightning" to "nemotron-3.5-lightning-free"), 20),
        FreeProvider("sambanova", "SambaNova", "https://api.sambanova.ai/v1", listOf(
            "SambaNova Gemma4" to "gemma-4-31B-it",
            "SambaNova gpt-oss-120b" to "gpt-oss-120b",
            "SambaNova GLM-5.3" to "GLM-5.3"), 45, vision = true, visionModels = setOf("gemma-4-31B-it")),
        FreeProvider("bazaarlink", "BazaarLink", "https://api.bazaarlink.ai/v1", listOf(
            "BazaarLink DeepSeek Flash" to "deepseek/deepseek-flash-free"), 47),
        FreeProvider("nvidia", "NVIDIA", "https://integrate.api.nvidia.com/v1", listOf(
            "NVIDIA Nemotron VL" to "nvidia/nemotron-3.5-super-vl-120b-a12b"), 55, vision = true, visionModels = setOf("nvidia/nemotron-3.5-super-vl-120b-a12b")),
        FreeProvider("kilo", "Kilo Gateway", "https://ai-gateway.kilo.ai/api/v1", listOf(
            "Kilo Nemotron VL (keyless)" to "nvidia/nemotron-3.5-super-vl:free",
            "Kilo Auto Free (keyless)" to "kilo-auto/free"), 200, vision = true, keyless = true, caution = true, visionModels = setOf("nvidia/nemotron-3.5-super-vl:free")),
        FreeProvider("xkiro", "xKiro", "https://api.xkiro.com/v1", listOf(
            "xKiro Qwen Omni Flash" to "qwen/qwen3.8-omni-flash:free"), 201, caution = true),
        FreeProvider("agnes", "Agnes AI", "https://apihub.agnes-ai.com/v1", listOf(
            "Agnes 3.0 Flash" to "agnes-3.0-flash",
            "Agnes 2.5 Flash" to "agnes-2.5-flash"), 202, caution = true),
        FreeProvider("aihorde", "AI Horde", "https://oai.aihorde.net/v1", listOf(
            "AI Horde Apertus (keyless)" to "koboldcpp/Apertus-v1.5-8B"), 90, keyless = true),
        FreeProvider("nara", "NaraRouter", "https://router.bynara.id/v1", listOf(
            "NaraRouter GLM Flash" to "glm-5.3-flash-free"), 203, caution = true),
        FreeProvider("sealion", "SEA-LION", "https://api.sea-lion.ai/v1", listOf(
            "SEA-LION Qwen 27B" to "aisingapore/Qwen-SEA-LION-v4.5-27B-IT"), 97),
    )
    val ids: List<String> = all.map { it.id }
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
            "Gemini Helium (free, flagship)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-helium",
            "Google AI Studio free tier; সবচেয়ে শক্তিশালী ভিশন ও জটিল পরিকল্পনার জন্য।"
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
            "Gemma 4 26B A4B (14.4K/day)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemma-4-26b-a4b-it",
            "দৈনিক ১৪.৪K free কল (১৬K TPM) — ছোট/Token-Saver ধাপের জন্য সেরা।"
        ),
        ModelPreset(
            "Gemma 4 31B (14.4K/day)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemma-4-31b-it",
            "দৈনিক ১৪.৪K free কল (১৬K TPM) — শক্তিশালী রিজনিং ও ছোট ট্রি ধাপের জন্য।"
        ),
        ModelPreset(
            "Gemini 3 Flash (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3-flash-preview",
            "কঠিন স্ক্রিন ও পরিকল্পনার জন্য; free limit ~২০/দিন (২৫০K TPM)।"
        ),
        ModelPreset(
            "Gemini 2.5 Flash-Lite (free)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-2.5-flash-lite",
            "দ্রুত ব্যাকআপ মডেল (~১০ RPM, ~২০/দিন, ২৫০K TPM)।"
        ),
        ModelPreset(
            "Gemini Robotics ER 2 (pointing)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-robotics-er-2-preview",
            "জটিল স্ক্রিনে সঠিক ট্যাপ/পয়েন্টিংয়ের জন্য বিশেষায়িত (~২০/দিন)।"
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
        ModelPreset("FreeAI Nemotron (free)", "https://www.freeai.com/api/v1",
            "nemotron-3.5-lightning-free", "freeai:KEY bulk import করুন।"),
        ModelPreset("Kilo Nemotron VL (keyless free)", "https://ai-gateway.kilo.ai/api/v1",
            "nvidia/nemotron-3.5-super-vl:free", "Key লাগে না; prompt শিখতে পারে — সতর্ক lane, সবার শেষে।"),
        ModelPreset("Agnes 3.0 Flash (free, caution)", "https://apihub.agnes-ai.com/v1",
            "agnes-3.0-flash", "agnes:KEY; prompt শিখতে পারে — সতর্ক lane।"),
        ModelPreset("BazaarLink DeepSeek (free)", "https://api.bazaarlink.ai/v1",
            "deepseek/deepseek-flash-free", "bazaarlink:KEY bulk import করুন।"),
        ModelPreset("xKiro Qwen Omni (free, caution)", "https://api.xkiro.com/v1",
            "qwen/qwen3.8-omni-flash:free", "xkiro:KEY; সতর্ক lane।"),
        ModelPreset("Open-AutoGLM (AutoGLM-Phone-9B)", "",
            "autoglm-phone-9b", "নিজের Open-AutoGLM / vLLM endpoint URL বসান।"),
        ModelPreset("Custom (OpenAI-compatible)", "", "", "নিজের base URL + model বসান।"),
        ModelPreset(
            "OpenRouter • Gemini 2.5 Flash (paid)",
            "https://openrouter.ai/api/v1",
            "google/gemini-2.5-flash",
            "OpenRouter ক্রেডিট থাকলে দ্রুত ও নির্ভুল ভিশন + থিংকিং অফ।"
        ),
        ModelPreset(
            "OpenRouter • Gemini 2.5 Lite (paid)",
            "https://openrouter.ai/api/v1",
            "google/gemini-2.5-flash-lite",
            "সবচেয়ে সাশ্রয়ী ও দ্রুত OpenRouter ক্রেডিট মডেল (~0.5s)।"
        ),
        ModelPreset(
            "OpenRouter • Qwen 2.5 VL 72B (paid)",
            "https://openrouter.ai/api/v1",
            "qwen/qwen2.5-vl-72b-instruct",
            "OpenRouter ক্রেডিট থাকলে GUI কো-অর্ডিনেট গ্রাউন্ডিং-এ সেরা Qwen VL।"
        )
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
    var skillPackUrl: String
        get() = prefs.getString("skillPackUrl", "") ?: ""
        set(v) = prefs.edit().putString("skillPackUrl", v.trim()).apply()
    var skillOnDemand: Boolean
        get() = prefs.getBoolean("skillOnDemand", true)
        set(v) = prefs.edit().putBoolean("skillOnDemand", v).apply()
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
    var smoothCursorEnabled: Boolean
        get() = prefs.getBoolean("smoothCursorEnabled", true)
        set(v) = prefs.edit().putBoolean("smoothCursorEnabled", v).apply()
    var hapticClickEnabled: Boolean
        get() = prefs.getBoolean("hapticClickEnabled", true)
        set(v) = prefs.edit().putBoolean("hapticClickEnabled", v).apply()
    var visualPointerOverlayEnabled: Boolean
        get() = prefs.getBoolean("visualPointerOverlayEnabled", prefs.getBoolean("mcpVisualOverlayEnabled", true))
        set(v) = prefs.edit().putBoolean("visualPointerOverlayEnabled", v).apply()
    var webrtcSignalingUrl: String
        get() = prefs.getString("webrtcSignalingUrl", "") ?: ""
        set(v) = prefs.edit().putString("webrtcSignalingUrl", v.trim()).apply()
    var webrtcVoiceEnabled: Boolean
        get() = prefs.getBoolean("webrtcVoiceEnabled", true)
        set(v) = prefs.edit().putBoolean("webrtcVoiceEnabled", v).apply()
    var webrtcScreenEnabled: Boolean
        get() = prefs.getBoolean("webrtcScreenEnabled", false)
        set(v) = prefs.edit().putBoolean("webrtcScreenEnabled", v).apply()
    var topPipOverlayEnabled: Boolean
        get() = prefs.getBoolean("topPipOverlayEnabled", false)
        set(v) = prefs.edit().putBoolean("topPipOverlayEnabled", v).apply()
    var confirmCountdownEnabled: Boolean
        get() = prefs.getBoolean("confirmCountdownEnabled", true)
        set(v) = prefs.edit().putBoolean("confirmCountdownEnabled", v).apply()
    var companionEnabled: Boolean
        get() = prefs.getBoolean("companionEnabled", true)
        set(v) = prefs.edit().putBoolean("companionEnabled", v).apply()
    var companionSoundEnabled: Boolean
        get() = prefs.getBoolean("companionSoundEnabled", true)
        set(v) = prefs.edit().putBoolean("companionSoundEnabled", v).apply()
    var companionRoamingEnabled: Boolean
        get() = prefs.getBoolean("companionRoamingEnabled", false)
        set(v) = prefs.edit().putBoolean("companionRoamingEnabled", v).apply()
    var companionSkin: String
        get() = prefs.getString("companionSkin", CompanionSkin.CAT.id) ?: CompanionSkin.CAT.id
        set(v) = prefs.edit().putString("companionSkin", CompanionSkin.fromId(v).id).apply()
    var companionShakeEnabled: Boolean
        get() = prefs.getBoolean("companionShakeEnabled", false)
        set(v) = prefs.edit().putBoolean("companionShakeEnabled", v).apply()
    var chromeCdpEnabled: Boolean
        get() = prefs.getBoolean("chromeCdpEnabled", false)
        set(v) = prefs.edit().putBoolean("chromeCdpEnabled", v).apply()
    var onboardingDone: Boolean
        get() = prefs.getBoolean("onboardingDone", false)
        set(v) = prefs.edit().putBoolean("onboardingDone", v).apply()
    var omniParserUrl: String
        get() = prefs.getString("omniParserUrl", "") ?: ""
        set(v) = prefs.edit().putString("omniParserUrl", v.trim()).apply()
    /** Use Shizuku (when running + permitted) for ALLOW-gated tap/swipe/type. */
    var shizukuControlEnabled: Boolean
        get() = prefs.getBoolean("shizukuControlEnabled", true)
        set(v) = prefs.edit().putBoolean("shizukuControlEnabled", v).apply()
    var debugOverlay: Boolean
        get() = prefs.getBoolean("debugOverlayV3", false)
        set(v) = prefs.edit().putBoolean("debugOverlayV3", v).apply()
    var ocrFallbackEnabled: Boolean
        get() = prefs.getBoolean("ocrFallbackEnabled", true)
        set(v) = prefs.edit().putBoolean("ocrFallbackEnabled", v).apply()
    var macrosEnabled: Boolean
        get() = prefs.getBoolean("macrosEnabled", true)
        set(v) = prefs.edit().putBoolean("macrosEnabled", v).apply()
    var tokenSaverEnabled: Boolean
        get() = prefs.getBoolean("tokenSaverEnabled", true)
        set(v) = prefs.edit().putBoolean("tokenSaverEnabled", v).apply()
    var stealthExecution: Boolean
        get() = prefs.getBoolean("stealthExecution", true)
        set(v) = prefs.edit().putBoolean("stealthExecution", v).apply()
    var strictVisionRouting: Boolean
        get() = prefs.getBoolean("strictVisionRouting", true)
        set(v) = prefs.edit().putBoolean("strictVisionRouting", v).apply()
    var plannerModel: String
        get() = prefs.getString("plannerModel", "") ?: ""
        set(v) = prefs.edit().putString("plannerModel", v.trim()).apply()
    var workerModel: String
        get() = prefs.getString("workerModel", "") ?: ""
        set(v) = prefs.edit().putString("workerModel", v.trim()).apply()
    var actionChunkingEnabled: Boolean
        get() = prefs.getBoolean("actionChunkingEnabled", true)
        set(v) = prefs.edit().putBoolean("actionChunkingEnabled", v).apply()
    var liveVisionEnabled: Boolean
        get() = prefs.getBoolean("liveVisionEnabled", true)
        set(v) = prefs.edit().putBoolean("liveVisionEnabled", v).apply()
    var visualLauncherMode: Boolean
        get() = prefs.getBoolean("visualLauncherMode", false)
        set(v) = prefs.edit().putBoolean("visualLauncherMode", v).apply()
    var groundingEnabled: Boolean
        get() = prefs.getBoolean("groundingEnabled", true)
        set(v) = prefs.edit().putBoolean("groundingEnabled", v).apply()
    var groundingBaseUrl: String
        get() = prefs.getString("groundingBaseUrl", "") ?: ""
        set(v) = prefs.edit().putString("groundingBaseUrl", v.trim()).apply()
    var groundingModel: String
        get() = prefs.getString("groundingModel", "gemini-robotics-er-2-preview") ?: "gemini-robotics-er-2-preview"
        set(v) = prefs.edit().putString("groundingModel", v.trim()).apply()
    fun saveGroundingKey(key: String) { saveEncrypted("groundingKeyEnc", key) }
    fun effectiveGroundingBaseUrl(): String =
        groundingBaseUrl.ifBlank {
            if (geminiKey().isNotBlank()) "https://generativelanguage.googleapis.com/v1beta/openai" else ""
        }
    fun effectiveGroundingModel(): String =
        groundingModel.ifBlank { "gemini-robotics-er-2-preview" }
    fun groundingKey(): String {
        val dedicated = readEncrypted("groundingKeyEnc")
        if (dedicated.isNotBlank()) return dedicated
        return if (effectiveGroundingBaseUrl().contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            geminiKey().ifBlank { apiKey() }
        } else apiKey()
    }
    fun hasGroundingKey(): Boolean = readEncrypted("groundingKeyEnc").isNotBlank()

    var serverBaseUrl: String
        get() = prefs.getString("serverBaseUrl", ServerFreeClient.DEFAULT_BASE) ?: ServerFreeClient.DEFAULT_BASE
        set(v) = prefs.edit().putString("serverBaseUrl", v.trim().trimEnd('/')).apply()
    fun saveServerPairing(id: String) = saveEncrypted("serverPairingEnc", id)
    fun serverPairing(): String = readEncrypted("serverPairingEnc")
    fun hasServerPairing(): Boolean = serverPairing().isNotBlank()
    /** "visitor" (auto, no code) or "owner" (older code/token pairing). */
    var serverPairingKind: String
        get() = prefs.getString("serverPairingKind", "") ?: ""
        set(v) = prefs.edit().putString("serverPairingKind", v).apply()
    /** User unpaired on purpose: do not auto-connect again until manual connect. */
    var serverConnectOptOut: Boolean
        get() = prefs.getBoolean("serverConnectOptOut", false)
        set(v) = prefs.edit().putBoolean("serverConnectOptOut", v).apply()
    var serverConnectLastAttemptMs: Long
        get() = prefs.getLong("serverConnectLastAttemptMs", 0L)
        set(v) = prefs.edit().putLong("serverConnectLastAttemptMs", v).apply()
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

    fun savePrimaryKeyForUrl(baseUrl: String, key: String): Boolean {
        val trimmed = key.trim()
        if (trimmed.isBlank()) return true
        return when (val providerId = ProviderKeyRouter.resolveProviderId(baseUrl, trimmed)) {
            "gemini" -> saveEncrypted("geminiKeyEnc", trimmed)
            "groq" -> saveEncrypted("groqKeyEnc", trimmed)
            "openrouter" -> saveEncrypted("openRouterKeyEnc", trimmed)
            null -> saveEncrypted("apiKeyEnc", trimmed)
            else -> {
                val existing = readEncrypted("pool_${providerId}Enc")
                    .split("\n").map { it.trim() }.filter { it.isNotBlank() }
                val merged = (listOf(trimmed) + existing).distinct()
                saveEncrypted("pool_${providerId}Enc", merged.joinToString("\n"))
            }
        }
    }

    fun testKeyForUrl(baseUrl: String): String {
        val matched = ProviderKeyRouter.matchProvider(baseUrl)
        return ProviderKeyRouter.resolveTestKey(
            matched = matched,
            genericApiKey = apiKey(),
            providerPool = matched?.let { keyPool(it.id) }.orEmpty()
        )
    }

    fun poolCounts(): Map<String, Int> =
        FreeProviders.ids.associateWith { keyPool(it).size }.filterValues { it > 0 }

    /**
     * Bulk import: one key per line. Optional "provider:key" prefix
     * (any FreeProviders id: freeai/agnes/bazaarlink/kilo/xkiro/aihorde/nara/sealion/zai/...); otherwise auto-detect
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
        for (provider in FreeProviders.ids) {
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
        fun add(label: String, base: String, model: String, key: String,
                priority: Int = 0, vision: Boolean = true, keyless: Boolean = false,
                pairingId: String = "") {
            if (base.isBlank() || model.isBlank()) return
            if (key.isBlank() && !keyless) return
            if (out.any { it.baseUrl == base && it.model == model && it.apiKey == key }) return
            out.add(ModelLane(label, base, model, key, priority, vision, pairingId))
        }
        // Selected inherits its provider tier/vision; a stored generic key is
        // never sent to a known free-provider host (key-leak guard).
        val matched = ProviderKeyRouter.matchProvider(baseUrl)
        val selectedKey = ProviderKeyRouter.resolveTestKey(
            matched = matched,
            genericApiKey = apiKey(),
            providerPool = matched?.let { keyPool(it.id) }.orEmpty()
        )
        add("Selected ($model)", baseUrl, model, selectedKey,
            priority = matched?.priority ?: 30,
            vision = if (matched == null) true else model in matched.visionModels,
            keyless = matched?.keyless == true)
        for (p in FreeProviders.all) {
            val keys = keyPool(p.id)
            if (p.keyless) {
                for ((label, m) in p.models) {
                    // any-string auth lanes (Kilo/UncloseAI/AI Horde) need a
                    // non-secret placeholder bearer; Pollinations needs none.
                    val anon = if (p.id == "pollinations") "" else "divepilot-free"
                    add(label, p.baseUrl, m, anon, p.priority, m in p.visionModels, keyless = true)
                }
            }
            if (p.id == "openrouter") {
                val paidModels = listOf(
                    "OpenRouter Gemini 2.5 Flash" to "google/gemini-2.5-flash",
                    "OpenRouter Gemini 2.5 Lite" to "google/gemini-2.5-flash-lite",
                    "OpenRouter Qwen 2.5 VL 72B" to "qwen/qwen2.5-vl-72b-instruct"
                )
                for ((i, rawKey) in keys.withIndex()) {
                    if (ModelClient.isOpenRouterPaidCapable(rawKey)) {
                        for ((label, m) in paidModels) {
                            add(if (keys.size > 1) "$label #${i + 1}" else label, p.baseUrl, m, rawKey, priority = 8, vision = true)
                        }
                    }
                }
            }
            for ((label, m) in p.models) {
                for ((i, rawKey) in keys.withIndex()) {
                    val base = p.baseUrl
                    val key = rawKey
                    add(if (keys.size > 1) "$label #${i + 1}" else label, base, m, key, p.priority, m in p.visionModels)
                }
            }
        }
        // Server free lanes: keys stay on the Website Builder server;
        // this app only presents its pairing id. Text-only (no screenshot).
        val pairing = serverPairing()
        if (pairing.isNotBlank()) {
            for ((laneId, label, prio) in ServerFreeClient.lanes) {
                add(label, serverBaseUrl, "free:$laneId", "", prio,
                    vision = false, keyless = true, pairingId = pairing)
            }
        }
        return out
    }

    fun availableVisionModels(): List<String> =
        lanes().filter { it.vision }.map { it.model }.distinct().ifEmpty {
            FreeProviders.all.flatMap { it.visionModels }.distinct()
        }

    private fun readEncrypted(pref: String): String {
        val blob = prefs.getString(pref, null) ?: return ""
        return try {
            val parts = blob.split(":", limit = 2)
            if (parts.size != 2) return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    fun hasApiKey(): Boolean = apiKey().isNotBlank()

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = try {
            (ks.getEntry("divepilot_key", null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (_: java.security.UnrecoverableKeyException) {
            try { ks.deleteEntry("divepilot_key") } catch (_: Exception) {}
            null
        }
        if (existing != null) return existing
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
