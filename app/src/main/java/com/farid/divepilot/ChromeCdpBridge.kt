package com.farid.divepilot

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Pure JVM-testable Phase 2 Chrome DevTools Protocol (CDP) foundation.
 * Strictly loopback-only (127.0.0.1 / localhost) and refuses sensitive/banking URLs.
 */
object ChromeCdpProtocol {
    const val DEFAULT_PORT = 9222
    const val ABSTRACT_SOCKET = "localabstract:chrome_devtools_remote"
    const val LOOPBACK_BASE = "http://127.0.0.1:$DEFAULT_PORT"

    data class CdpTab(
        val id: String,
        val title: String,
        val url: String,
        val type: String,
        val wsUrl: String
    )

    private val loopbackRegex = Regex("""^(http|ws)://(127\.0\.0\.1|localhost):(\d{1,5})(?:/|\?|$)""", RegexOption.IGNORE_CASE)

    fun isSafeLoopbackUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        val match = loopbackRegex.find(trimmed) ?: return false
        val port = match.groupValues[3].toIntOrNull() ?: return false
        return port in 1..65535
    }

    fun canAutomateUrl(url: String): Boolean {
        val check = OpenUrlPolicy.validate(url)
        return check.allowed && !ChromeIntentPlanner.isSensitiveWebUrl(check.normalizedUrl)
    }

    /** Parse Chrome's `/json` target list without relying on Android `org.json` inside pure JVM tests. */
    fun parseTabsJson(rawJson: String?, maxTabs: Int = 30): List<CdpTab> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val out = ArrayList<CdpTab>()
        val objRe = Regex("""\{[^{}]+\}""")
        for (m in objRe.findAll(rawJson)) {
            if (out.size >= maxTabs) break
            val o = m.value
            val type = ActionParser.stringField(o, "type").orEmpty().lowercase(Locale.US)
            if (type != "page") continue
            val id = ActionParser.stringField(o, "id").orEmpty()
            val url = ActionParser.stringField(o, "url").orEmpty()
            val title = ActionParser.stringField(o, "title").orEmpty()
            val wsUrl = ActionParser.stringField(o, "webSocketDebuggerUrl").orEmpty()
            if (id.isNotBlank() && (wsUrl.isBlank() || isSafeLoopbackUrl(wsUrl))) {
                out.add(CdpTab(id = id, title = title.take(80), url = url.take(200), type = type, wsUrl = wsUrl))
            }
        }
        return out
    }
}

/**
 * Optional OFF-by-default Phase 2 Shizuku + Local CDP Turbo Lane probe & tab helper.
 * When Shizuku/USB debugging/port-forward isn't active, returns empty/false cleanly
 * so ChromeController falls back transparently to Level 1/2 Accessibility automation.
 */
object ChromeCdpBridge {
    private const val TIMEOUT_MS = 650

    fun status(context: Context, cdpEnabled: Boolean): JSONObject {
        val shizukuReady = try {
            ShizukuController.status(context) == ShizukuController.Status.READY
        } catch (_: Exception) {
            false
        }
        val tabs = if (cdpEnabled) listTabsIfAvailable(context, true) else emptyList()
        return JSONObject()
            .put("enabled", cdpEnabled)
            .put("shizukuReady", shizukuReady)
            .put("endpoint", ChromeCdpProtocol.LOOPBACK_BASE)
            .put("socket", ChromeCdpProtocol.ABSTRACT_SOCKET)
            .put("reachable", tabs.isNotEmpty())
            .put("tabCount", tabs.size)
    }

    fun listTabsIfAvailable(context: Context, cdpEnabled: Boolean): List<ChromeCdpProtocol.CdpTab> {
        if (!cdpEnabled) return emptyList()
        return try {
            val conn = (URL("${ChromeCdpProtocol.LOOPBACK_BASE}/json").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
            }
            try {
                if (conn.responseCode !in 200..299) return emptyList()
                val body = conn.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(8192)
                    val sb = StringBuilder()
                    var total = 0
                    while (total < 262_144) {
                        val n = reader.read(buf, 0, minOf(buf.size, 262_144 - total))
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                        total += n
                    }
                    sb.toString()
                }
                ChromeCdpProtocol.parseTabsJson(body)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun openTabIfAvailable(context: Context, cdpEnabled: Boolean, rawUrl: String): Boolean {
        if (!cdpEnabled || !ChromeCdpProtocol.canAutomateUrl(rawUrl)) return false
        return try {
            val encoded = URLEncoder.encode(rawUrl, "UTF-8")
            val endpoint = "${ChromeCdpProtocol.LOOPBACK_BASE}/json/new?$encoded"
            if (!ChromeCdpProtocol.isSafeLoopbackUrl(endpoint)) return false
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }
}
