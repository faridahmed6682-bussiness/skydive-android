package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests: Developer-Options power policy + UI-dump parsing. */
class DevPowerTest {

    @Test fun animationWriteAllowlistIsExact() {
        for (key in DevPower.ANIMATION_KEYS) {
            assertTrue(
                ShellPolicy.validate(listOf("settings", "put", "global", key, "0")).allowed
            )
            assertTrue(
                ShellPolicy.validate(listOf("settings", "put", "global", key, "1.0")).allowed
            )
            assertTrue(
                ShellPolicy.validate(listOf("settings", "delete", "global", key)).allowed
            )
        }
        val banned = listOf(
            // Other keys / namespaces can never be written.
            listOf("settings", "put", "global", "stay_on_while_plugged_in", "7"),
            listOf("settings", "put", "global", "adb_enabled", "1"),
            listOf("settings", "put", "secure", "window_animation_scale", "0"),
            listOf("settings", "put", "system", "screen_off_timeout", "999999"),
            listOf("settings", "delete", "global", "android_id"),
            // Value shapes: no sign, exponent, unit, overflow, extra args.
            listOf("settings", "put", "global", "window_animation_scale", "-1"),
            listOf("settings", "put", "global", "window_animation_scale", "1e2"),
            listOf("settings", "put", "global", "window_animation_scale", "11"),
            listOf("settings", "put", "global", "window_animation_scale", "0", "extra"),
            listOf("settings", "put", "global", "window_animation_scale"),
            listOf("settings", "delete", "global", "window_animation_scale", "0")
        )
        for (argv in banned) {
            assertFalse("should reject $argv", ShellPolicy.validate(argv).allowed)
        }
        // Read path unchanged: animation keys readable, identifiers not.
        assertTrue(
            ShellPolicy.validate(
                listOf("settings", "get", "global", "window_animation_scale")
            ).allowed
        )
        assertFalse(
            ShellPolicy.validate(listOf("settings", "get", "secure", "android_id")).allowed
        )
    }

    @Test fun uiDumpArgvIsExactFixedFileOnly() {
        assertTrue(ShellPolicy.validate(DevPower.uiDumpArgv()).allowed)
        assertTrue(ShellPolicy.validate(DevPower.uiDumpCatArgv()).allowed)
        assertTrue(ShellPolicy.validate(DevPower.uiDumpRmArgv()).allowed)
        val banned = listOf(
            listOf("uiautomator", "dump", "/sdcard/window_dump.xml"),
            listOf("uiautomator", "dump", "--windows", DevPower.UI_DUMP_PATH),
            listOf("uiautomator", "dump"),
            listOf("cat", "/data/local/tmp/other.xml"),
            listOf("cat", "/etc/passwd"),
            listOf("rm", "/data/local/tmp/other.xml"),
            listOf("rm", "-rf", "/data/local/tmp"),
            listOf("rm", DevPower.UI_DUMP_PATH, "extra")
        )
        for (argv in banned) {
            assertFalse("should reject $argv", ShellPolicy.validate(argv).allowed)
        }
    }

    @Test fun originalsRoundTripAndRestorePlan() {
        val originals = mapOf<String, String?>(
            "window_animation_scale" to "1.0",
            "transition_animation_scale" to null,
            "animator_duration_scale" to "0.5"
        )
        val decoded = DevPower.decodeOriginals(DevPower.encodeOriginals(originals))
        assertEquals(originals, decoded)
        // Unset restores by delete, set restores verbatim by put.
        assertEquals(
            listOf("settings", "delete", "global", "transition_animation_scale"),
            DevPower.restoreArgv("transition_animation_scale", null)
        )
        assertEquals(
            listOf("settings", "put", "global", "window_animation_scale", "1.0"),
            DevPower.restoreArgv("window_animation_scale", "1.0")
        )
        // Corrupt snapshots are refused, never guessed.
        assertNull(DevPower.decodeOriginals(null))
        assertNull(DevPower.decodeOriginals(""))
        assertNull(DevPower.decodeOriginals("window_animation_scale=1.0"))
        assertNull(
            DevPower.decodeOriginals(
                "window_animation_scale=evil\n" +
                    "transition_animation_scale=\nanimator_duration_scale=1"
            )
        )
        assertNull(
            DevPower.decodeOriginals(
                "adb_enabled=1\ntransition_animation_scale=\nanimator_duration_scale=1"
            )
        )
    }

    @Test fun animationScaleValidation() {
        assertTrue(DevPower.isValidAnimationScale("0"))
        assertTrue(DevPower.isValidAnimationScale("0.5"))
        assertTrue(DevPower.isValidAnimationScale("10"))
        assertTrue(DevPower.isValidAnimationScale("1.5"))
        // Canonical set only: custom/free-float values fail closed.
        assertFalse(DevPower.isValidAnimationScale("0.25"))
        assertFalse(DevPower.isValidAnimationScale("3"))
        assertFalse(DevPower.isValidAnimationScale("10.5"))
        assertFalse(DevPower.isValidAnimationScale(""))
        assertFalse(DevPower.isValidAnimationScale(".5"))
        assertFalse(DevPower.isValidAnimationScale("1."))
        assertFalse(DevPower.isValidAnimationScale("01"))
        assertTrue(DevPower.isAnimationOff("0"))
        assertTrue(DevPower.isAnimationOff("0.0"))
        assertFalse(DevPower.isAnimationOff("1.0"))
        assertFalse(DevPower.isAnimationOff(null))
        assertFalse(DevPower.isAnimationOff("null"))
    }

    @Test fun dumpGateIsSparseCappedAndCooledDown() {
        // Rich tree never dumps.
        assertFalse(DevPower.shouldDumpTree(20, 100_000L, 0L, 0, "com.a", ""))
        // First sparse screen dumps.
        assertTrue(DevPower.shouldDumpTree(2, 100_000L, 0L, 0, "com.a", ""))
        // Cooldown blocks an immediate second dump.
        assertFalse(DevPower.shouldDumpTree(2, 105_000L, 100_000L, 1, "com.b", "com.a"))
        // Same package back-to-back is refused even after cooldown.
        assertFalse(DevPower.shouldDumpTree(2, 200_000L, 100_000L, 1, "com.a", "com.a"))
        // Different package after cooldown may dump.
        assertTrue(DevPower.shouldDumpTree(2, 200_000L, 100_000L, 1, "com.b", "com.a"))
        // Per-task cap.
        assertFalse(
            DevPower.shouldDumpTree(0, 500_000L, 100_000L, DevPower.DUMP_MAX_PER_TASK, "com.c", "com.b")
        )
    }

    @Test fun execBodySplitsExitCode() {
        assertEquals("UI hierchary dumped to: x\n", DevPower.execBody("0\nUI hierchary dumped to: x\n"))
        assertNull(DevPower.execBody("-1\nblocked:settings_shape:put"))
        assertNull(DevPower.execBody("-2\ntimeout"))
        assertNull(DevPower.execBody(null))
        assertNull(DevPower.execBody("garbage"))
    }

    @Test fun parseUiDumpElementsAndPasswordRedaction() {
        val xml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout"
                    package="com.example" content-desc="" clickable="false" enabled="true"
                    scrollable="false" long-clickable="false" password="false"
                    bounds="[0,0][1080,2400]">
                <node index="0" text="Search" resource-id="com.example:id/search_btn"
                      class="android.widget.Button" package="com.example" content-desc=""
                      clickable="true" enabled="true" scrollable="false"
                      long-clickable="false" password="false" bounds="[40,200][520,320]" />
                <node index="1" text="hunter2secret" resource-id="com.example:id/password"
                      class="android.widget.EditText" package="com.example"
                      content-desc="Password" clickable="true" enabled="true"
                      scrollable="false" long-clickable="false" password="true"
                      bounds="[40,400][1040,520]" />
                <node index="2" text="Welcome &amp; hello" resource-id=""
                      class="android.widget.TextView" package="com.example" content-desc=""
                      clickable="false" enabled="true" scrollable="false"
                      long-clickable="false" password="false" bounds="[40,600][900,700]" />
                <node index="3" text="Offscreen" resource-id=""
                      class="android.widget.Button" package="com.example" content-desc=""
                      clickable="true" enabled="true" scrollable="false"
                      long-clickable="false" password="false" bounds="[0,3000][500,3200]" />
              </node>
            </hierarchy>
        """.trimIndent()
        val elems = DevPower.parseUiDump(xml, 1080, 2400)
        assertEquals(3, elems.size)
        assertEquals("button", elems[0].kind)
        assertEquals("Search", elems[0].label)
        assertEquals("search_btn", elems[0].resId)
        assertTrue(elems[0].cx in 200..320)
        // Password value never survives; only its description labels it.
        assertEquals("input", elems[1].kind)
        assertEquals("Password", elems[1].label)
        assertFalse(elems.any { it.label.contains("hunter2secret") })
        assertEquals("text", elems[2].kind)
        assertEquals("Welcome & hello", elems[2].label)
        assertEquals(listOf("e1", "e2", "e3"), elems.map { it.id })
    }

    @Test fun verifyExpectedVerdicts() {
        fun el(label: String, state: String = "") =
            ScreenElement("e1", "button", label, 500, 500, 400, 450, 600, 550, "", state)
        val before = listOf(el("Play"), el("Settings"))
        // App switch is concrete proof.
        assertEquals(
            DevPower.VerifyVerdict.CONFIRMED,
            DevPower.verifyExpected("tap", "Play", "com.a", "com.b", before, before)
        )
        // Identical tree is no-change.
        assertEquals(
            DevPower.VerifyVerdict.NO_CHANGE,
            DevPower.verifyExpected("tap", "Play", "com.a", "com.a", before, before)
        )
        // Target now checked is concrete proof.
        assertEquals(
            DevPower.VerifyVerdict.CONFIRMED,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.a", before,
                listOf(el("Play", "checked"), el("Settings"))
            )
        )
        // Target vanished while screen changed (navigation/dialog).
        assertEquals(
            DevPower.VerifyVerdict.CONFIRMED,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.a", before, listOf(el("Pause"))
            )
        )
        // Unrelated churn is changed-but-unproven, never confirmed.
        assertEquals(
            DevPower.VerifyVerdict.CHANGED,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.a", before,
                listOf(el("Play"), el("Settings"), el("New banner"))
            )
        )
        // No tree at all is unverifiable, not success.
        assertEquals(
            DevPower.VerifyVerdict.UNVERIFIABLE,
            DevPower.verifyExpected("tap", "Play", "com.a", "com.a", emptyList(), emptyList())
        )
        // Scroll/type/wait with identical signature is NOT no-change.
        for (action in listOf("scroll_down", "swipe", "wait", "type", "enter")) {
            assertEquals(
                action,
                DevPower.VerifyVerdict.UNVERIFIABLE,
                DevPower.verifyExpected(action, "", "com.a", "com.a", before, before)
            )
        }
        // Already-checked target + unrelated churn is not proof.
        assertEquals(
            DevPower.VerifyVerdict.CHANGED,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.a",
                listOf(el("Play", "checked"), el("Settings")),
                listOf(el("Play", "checked"), el("Settings"), el("Banner"))
            )
        )
        // Dump-vs-accessibility trees are incomparable (except pkg).
        assertEquals(
            DevPower.VerifyVerdict.UNVERIFIABLE,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.a", before, emptyList(),
                comparable = false
            )
        )
        assertEquals(
            DevPower.VerifyVerdict.CONFIRMED,
            DevPower.verifyExpected(
                "tap", "Play", "com.a", "com.b", before, emptyList(),
                comparable = false
            )
        )
    }

    @Test fun parseUiDumpRejectsErrorAndGarbage() {
        assertTrue(DevPower.parseUiDump(null, 1080, 2400).isEmpty())
        assertTrue(DevPower.parseUiDump("", 1080, 2400).isEmpty())
        assertTrue(
            DevPower.parseUiDump("ERROR: could not get idle state.", 1080, 2400).isEmpty()
        )
        assertTrue(DevPower.parseUiDump("<hierarchy></hierarchy>", 0, 2400).isEmpty())
        assertTrue(DevPower.parseUiDump("not xml at all", 1080, 2400).isEmpty())
    }
}
