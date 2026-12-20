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

    @Test fun everyProviderHasHttpsBaseAndModel() {
        for (p in FreeProviders.all) {
            assertTrue(p.id, p.baseUrl.startsWith("https://"))
            assertTrue(p.id, p.models.isNotEmpty() && p.models.all { it.second.isNotBlank() })
        }
    }
}
