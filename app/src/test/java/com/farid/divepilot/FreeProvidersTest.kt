package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeProvidersTest {
    @Test fun onlyWorkingEightPlusZaiAndCore() {
        val expected = listOf(
            "gemini", "groq", "openrouter", "sambanova", "nvidia", "zai",
            "freeai", "agnes", "bazaarlink", "kilo", "xkiro", "aihorde",
            "nara", "sealion"
        )
        assertEquals(expected.toSet(), FreeProviders.ids.toSet())
        assertEquals(FreeProviders.ids.size, FreeProviders.ids.toSet().size)
    }

    @Test fun cautionLanesAreFinalTier() {
        val cleanMax = FreeProviders.all.filter { !it.caution }.maxOf { it.priority }
        assertTrue(FreeProviders.all.filter { it.caution }.all { it.priority > cleanMax })
        assertEquals(
            setOf("kilo", "aihorde"),
            FreeProviders.all.filter { it.keyless }.map { it.id }.toSet()
        )
    }

    @Test fun perModelVision() {
        val zai = FreeProviders.all.first { it.id == "zai" }
        assertFalse("glm-4.5-flash" in zai.visionModels)
        assertTrue("glm-4.6v-flash" in zai.visionModels)
        for (id in listOf("sealion", "aihorde", "freeai", "agnes", "bazaarlink", "xkiro", "nara")) {
            assertTrue(id, FreeProviders.all.first { it.id == id }.visionModels.isEmpty())
        }
    }

    @Test fun serverLanesNineProvidersCautionLast() {
        assertEquals(
            listOf("zai","freeai","bazaarlink","aihorde","sealion","kilo","xkiro","agnes","nara"),
            ServerFreeClient.lanes.map { it.first }
        )
        assertTrue(ServerFreeClient.lanes.all { it.second.isNotBlank() })
        val cleanMax = ServerFreeClient.lanes.take(5).maxOf { it.third }
        assertTrue(ServerFreeClient.lanes.drop(5).all { it.third > cleanMax })
        val directVisionMax = FreeProviders.all
            .filter { it.vision && !it.caution }
            .maxOf { it.priority }
        assertTrue(ServerFreeClient.lanes.all { it.third > directVisionMax })
        assertEquals("https://website-builder-agent-1vp3.onrender.com",
            ServerFreeClient.originOf(ServerFreeClient.DEFAULT_BASE))
    }

    @Test fun serverPairingHeaderAndKeyScope() {
        val serverHeaders = FailoverPolicy.requestHeaders(apiKey = "", pairingId = "pair-123")
        assertEquals(listOf("x-nexus-pairing" to "pair-123"), serverHeaders)
        val directHeaders = FailoverPolicy.requestHeaders(apiKey = "sk-abc", pairingId = "")
        assertEquals(listOf("Authorization" to "Bearer sk-abc"), directHeaders)

        val zaiScope = FailoverPolicy.keyScope(ServerFreeClient.DEFAULT_BASE, "free:zai", "empty", "pfp", hasPairing = true)
        val freeAiScope = FailoverPolicy.keyScope(ServerFreeClient.DEFAULT_BASE, "free:freeai", "empty", "pfp", hasPairing = true)
        assertTrue(zaiScope != freeAiScope)
    }

    @Test fun rateLimitAndQuotaAwareRouting() {
        assertEquals(12_000L, RateLimitParser.parseDurationMs("12"))
        assertEquals(90_000L, RateLimitParser.parseDurationMs("1m30s"))
        assertEquals(250L, RateLimitParser.parseDurationMs("250ms"))
        val groqQ = RateLimitParser.parse(
            remainingRequests = "28",
            remainingTokens = "5500",
            resetRequests = "4s",
            resetTokens = "12s",
            retryAfter = null,
            nowMs = 1_000L
        )!!
        assertEquals("5k tok · 28 req", RateLimitParser.formatCompact(groqQ))
        assertEquals(0, FailoverPolicy.quotaRank(groqQ, nowMs = 2_000L))

        val lowQ = QuotaInfo(remainingRequests = 0, remainingTokens = 200, updatedAtMs = 1_000L)
        assertEquals(1, FailoverPolicy.quotaRank(lowQ, nowMs = 2_000L))
        assertTrue(FailoverPolicy.verifiedRank(true) < FailoverPolicy.verifiedRank(false))
        assertEquals(15_000L, FailoverPolicy.effectiveCooldownMs(429, 15_000L))
    }

    @Test fun everyProviderHasHttpsBaseAndModel() {
        for (p in FreeProviders.all) {
            assertTrue(p.id, p.baseUrl.startsWith("https://"))
            assertTrue(p.id, p.models.isNotEmpty() && p.models.all { it.second.isNotBlank() })
        }
    }

    @Test fun primaryKeyRoutingAndTestFallback() {
        assertEquals("gemini", ProviderKeyRouter.resolveProviderId("https://example.com/v1", "AIzaSyTest123456"))
        assertEquals("groq", ProviderKeyRouter.resolveProviderId("https://example.com/v1", "gsk_test_123456"))
        assertEquals("openrouter", ProviderKeyRouter.resolveProviderId("https://example.com/v1", "sk-or-v1-123456"))
        assertEquals("nvidia", ProviderKeyRouter.resolveProviderId("https://example.com/v1", "nvapi-123456"))
        assertEquals("sambanova", ProviderKeyRouter.resolveProviderId("https://api.sambanova.ai/v1", "custom-samba-token"))
        assertEquals("zai", ProviderKeyRouter.resolveProviderId("https://api.z.ai/api/paas/v4", "zhipu-token-123"))
        assertEquals(null, ProviderKeyRouter.resolveProviderId("https://ai-gateway.kilo.ai/api/v1", "random-token"))
        assertEquals(null, ProviderKeyRouter.resolveProviderId("https://my-vllm.example.com/v1", "my-custom-key"))

        val customResolved = ProviderKeyRouter.resolveTestKey(
            matched = ProviderKeyRouter.matchProvider("https://my-vllm.example.com/v1"),
            genericApiKey = "my-custom-key",
            providerPool = emptyList()
        )
        assertEquals("my-custom-key", customResolved)

        val keylessResolved = ProviderKeyRouter.resolveTestKey(
            matched = ProviderKeyRouter.matchProvider("https://ai-gateway.kilo.ai/api/v1"),
            genericApiKey = "should-not-leak",
            providerPool = emptyList()
        )
        assertEquals("divepilot-free", keylessResolved)

        val sambaResolved = ProviderKeyRouter.resolveTestKey(
            matched = ProviderKeyRouter.matchProvider("https://api.sambanova.ai/v1"),
            genericApiKey = "should-not-leak",
            providerPool = listOf("samba-secret-key")
        )
        assertEquals("samba-secret-key", sambaResolved)
    }
}
