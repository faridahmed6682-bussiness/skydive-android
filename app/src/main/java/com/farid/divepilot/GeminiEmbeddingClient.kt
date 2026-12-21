package com.farid.divepilot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/** Pure JVM-testable vector math and JSON helpers for Gemini Embedding 2 / 1 semantic search. */
object EmbeddingMath {
    val MODELS = listOf("gemini-embedding-2", "gemini-embedding-001", "gemini-embedding-1")

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= 1e-12) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun parseEmbeddingValues(rawJson: String): FloatArray? {
        val valuesIdx = rawJson.indexOf("\"values\"")
        if (valuesIdx < 0) return null
        val start = rawJson.indexOf('[', valuesIdx)
        val end = rawJson.indexOf(']', start + 1)
        if (start < 0 || end <= start) return null
        val nums = rawJson.substring(start + 1, end)
            .split(',')
            .mapNotNull { it.trim().toFloatOrNull() }
        return if (nums.isEmpty()) null else nums.toFloatArray()
    }

    fun scoreCandidates(
        queryVec: FloatArray,
        candidateVecs: Map<String, FloatArray>,
        maxBoost: Float = 16f
    ): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, vec) in candidateVecs) {
            val sim = cosineSimilarity(queryVec, vec)
            if (sim > 0.35f) out[id] = ((sim - 0.35f) / 0.65f * maxBoost).coerceIn(0f, maxBoost)
        }
        return out
    }
}

/**
 * Semantic skill & macro search powered by Gemini Embedding 2 / 1 (1K RPD each, 100 RPM).
 * Caches vectors in memory so repeated goals over the same skill pack never re-embed rules.
 */
object GeminiEmbeddingClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private const val MAX_CACHE_ENTRIES = 500
    private val cacheLock = Any()
    private val vectorCache = object : LinkedHashMap<String, FloatArray>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val backoffUntilMs = AtomicLong(0L)
    private const val BACKOFF_DURATION_MS = 10 * 60_000L

    fun isAvailable(): Boolean = System.currentTimeMillis() >= backoffUntilMs.get()

    private fun embedSingle(apiKey: String, text: String, preferredModel: String? = null): Pair<FloatArray, String>? {
        val cleanText = text.trim().take(500)
        if (cleanText.isBlank() || apiKey.isBlank() || !isAvailable()) return null
        val cacheKey = cleanText.lowercase()
        synchronized(cacheLock) {
            vectorCache[cacheKey]?.let { return it to (preferredModel ?: EmbeddingMath.MODELS.first()) }
        }
        val models = if (preferredModel != null) {
            (listOf(preferredModel) + EmbeddingMath.MODELS).distinct()
        } else EmbeddingMath.MODELS
        for (model in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:embedContent"
            val body = JSONObject().apply {
                put("model", "models/$model")
                put("content", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", cleanText)))
                })
            }
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey.trim())
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody(jsonMediaType))
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in listOf(401, 403)) {
                        backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_DURATION_MS)
                        return null
                    }
                    if (code !in 200..299) {
                        if (code == 404 && model == models.last()) {
                            backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_DURATION_MS)
                        }
                        continue
                    }
                    val raw = resp.body?.string().orEmpty()
                    val vec = parseWithOrgJson(raw) ?: continue
                    synchronized(cacheLock) { vectorCache[cacheKey] = vec }
                    return vec to model
                }
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private fun batchEmbed(apiKey: String, texts: List<String>, model: String): List<FloatArray?> {
        if (texts.isEmpty() || apiKey.isBlank() || !isAvailable()) return emptyList()
        val results = arrayOfNulls<FloatArray>(texts.size)
        val missingIdx = ArrayList<Int>()
        synchronized(cacheLock) {
            texts.forEachIndexed { idx, t ->
                val cached = vectorCache[t.trim().take(500).lowercase()]
                if (cached != null) results[idx] = cached else missingIdx.add(idx)
            }
        }
        if (missingIdx.isEmpty()) return results.toList()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:batchEmbedContents"
        val reqArr = JSONArray()
        for (idx in missingIdx) {
            reqArr.put(JSONObject().apply {
                put("model", "models/$model")
                put("content", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", texts[idx].trim().take(500))))
                })
            })
        }
        val body = JSONObject().put("requests", reqArr)
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey.trim())
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return results.toList()
                val embeddings = JSONObject(resp.body?.string().orEmpty()).optJSONArray("embeddings")
                    ?: return results.toList()
                synchronized(cacheLock) {
                    for (i in 0 until minOf(embeddings.length(), missingIdx.size)) {
                        val vals = embeddings.optJSONObject(i)?.optJSONArray("values") ?: continue
                        val arr = FloatArray(vals.length()) { vals.optDouble(it, 0.0).toFloat() }
                        val origIdx = missingIdx[i]
                        results[origIdx] = arr
                        vectorCache[texts[origIdx].trim().take(500).lowercase()] = arr
                    }
                }
                results.toList()
            }
        } catch (_: Exception) {
            results.toList()
        }
    }

    private fun parseWithOrgJson(raw: String): FloatArray? {
        try {
            val vals = JSONObject(raw).optJSONObject("embedding")?.optJSONArray("values")
            if (vals != null && vals.length() > 0) {
                return FloatArray(vals.length()) { vals.optDouble(it, 0.0).toFloat() }
            }
        } catch (_: Exception) {}
        return EmbeddingMath.parseEmbeddingValues(raw)
    }

    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Zero-latency lookup (0 ms, memory-only): scores candidates using only already-cached vectors.
     * Never performs network I/O on the agent step hot path.
     */
    fun getCachedSkillScores(goal: String, candidates: List<SkillRule>): Map<String, Float> {
        if (goal.isBlank() || candidates.isEmpty()) return emptyMap()
        val goalKey = goal.trim().take(500).lowercase()
        val capped = candidates.take(24)
        val (queryVec, map) = synchronized(cacheLock) {
            val q = vectorCache[goalKey] ?: return emptyMap()
            val m = HashMap<String, FloatArray>()
            for (r in capped) {
                val textKey = "${r.pkgPrefix} ${r.intentTags.joinToString(" ")} ${r.rule}".trim().take(500).lowercase()
                val v = vectorCache[textKey]
                if (v != null && v.size == q.size) m[r.id] = v
            }
            q to m
        }
        return if (map.isEmpty()) emptyMap() else EmbeddingMath.scoreCandidates(queryVec, map)
    }

    /**
     * Non-blocking background warmer: fetches & caches vectors for future steps without delaying the current step.
     */
    fun warmSkillScoresAsync(apiKey: String, goal: String, candidates: List<SkillRule>) {
        if (apiKey.isBlank() || goal.isBlank() || candidates.isEmpty() || !isAvailable()) return
        if (!warming.compareAndSet(false, true)) return
        val goalCopy = goal
        val capped = candidates.take(24)
        Thread({
            try {
                computeSkillScores(apiKey, goalCopy, capped)
            } catch (_: Exception) {
            } finally {
                warming.set(false)
            }
        }, "DivePilot-EmbedWarm").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Computes semantic boost scores (0..16) for candidate rules against the active user goal.
     * Uses batchEmbedContents so re-ranking 20 rules costs only 2 API calls (1 query + 1 batch),
     * and 0 calls when cached!
     */
    fun computeSkillScores(apiKey: String, goal: String, candidates: List<SkillRule>): Map<String, Float> {
        if (apiKey.isBlank() || goal.isBlank() || candidates.isEmpty() || !isAvailable()) return emptyMap()
        val capped = candidates.take(24)
        val (queryVec, model) = embedSingle(apiKey, goal) ?: return emptyMap()
        val texts = capped.map { "${it.pkgPrefix} ${it.intentTags.joinToString(" ")} ${it.rule}" }
        val vecs = batchEmbed(apiKey, texts, model)
        val map = HashMap<String, FloatArray>()
        capped.forEachIndexed { idx, r ->
            val v = vecs.getOrNull(idx)
            if (v != null && v.size == queryVec.size) map[r.id] = v
        }
        return EmbeddingMath.scoreCandidates(queryVec, map)
    }
}
