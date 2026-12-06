package com.friday.node.ml

import com.friday.node.utils.CryptoUtils
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BurnoutLoraEngineTest {

    @Test
    fun safeTruncatePreservesUtf16SurrogatePairs() {
        val emoji = "\uD83D\uDE02" // 😂
        val s = "ab$emoji" // indices: 0='a', 1='b', 2=high, 3=low
        val truncated = BurnoutLoraEngine.safeTruncate(s, 3)
        assertEquals("ab", truncated)
    }

    @Test
    fun formatTelemetryPromptClampsFieldsAndRemovesNewlines() {
        val prompt = BurnoutLoraEngine.formatTelemetryPrompt(
            appName = "Slack",
            hour = 99,
            sessionMinutes = 0,
            notificationsCount = -4,
            typingCadenceMs = 200L,
            text = "Line1\nLine2",
            errors = 3
        )
        assertTrue(prompt.contains("[APP] Slack [HOUR] 23 [SESSION_MIN] 1 [NOTIF] 0 [WPM] 60 [ERRORS] 3 [TEXT] Line1 Line2"))
    }

    @Test
    fun verifyValidSha256FailsClosedOnMissingNullOrBadSignature() {
        val goodSha = "a".repeat(64)
        val valid = JSONObject().put("available", true).put("sha256", goodSha)
        assertEquals(goodSha, BurnoutLoraEngine.verifyValidSha256(valid) { true })
        assertNull(BurnoutLoraEngine.verifyValidSha256(valid) { false })
        assertNull(BurnoutLoraEngine.verifyValidSha256(JSONObject().put("available", true).put("sha256", JSONObject.NULL)) { true })
        assertNull(BurnoutLoraEngine.verifyValidSha256(JSONObject().put("available", true).put("sha256", "not-hex")) { true })
        assertNull(BurnoutLoraEngine.verifyValidSha256(JSONObject().put("available", false).put("sha256", goodSha)) { true })
    }

    @Test(expected = IllegalArgumentException::class)
    fun tokenizerRejectsTooSmallMaxLength() {
        val dir = File("src/main/assets/roberta_tokenizer")
        val vocab = File(dir, "vocab.json").inputStream()
        val merges = File(dir, "merges.txt").inputStream()
        val base = RobertaTokenizer.fromStreams(vocab, merges)
        // Re-construct with invalid maxLength = 1 via reflection-free fresh stream
        val v2 = File(dir, "vocab.json").inputStream().bufferedReader().use { it.readText() }
        val obj = JSONObject(v2)
        val map = obj.keys().asSequence().associateWith { obj.getInt(it) }
        RobertaTokenizer(map, emptyMap(), maxLength = 1)
        assertTrue(base.maxLength >= 2)
    }
}
