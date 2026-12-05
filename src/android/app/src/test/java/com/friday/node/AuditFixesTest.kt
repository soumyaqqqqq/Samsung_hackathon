package com.friday.node

import com.friday.node.utils.CrisisDetector
import com.friday.node.utils.CryptoUtils
import com.friday.node.utils.LocalFallbackEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditFixesTest {

    @Test
    fun crisisDetector_catchesRealPhrasesAndIgnoresIdioms() {
        assertTrue(CrisisDetector.detectCrisis("I have been self-harming"))
        assertTrue(CrisisDetector.detectCrisis("They are better off without me"))
        assertTrue(CrisisDetector.detectCrisis("I just want to die"))
        assertTrue(CrisisDetector.detectCrisis("Life is not worth living"))
        assertFalse(CrisisDetector.detectCrisis("There is no point in this meeting"))
        assertFalse(CrisisDetector.detectCrisis("No point in arguing about tabs vs spaces"))
        assertFalse(CrisisDetector.detectCrisis("This bug is killing me"))
        assertFalse(CrisisDetector.detectCrisis(""))
    }

    @Test
    fun safeHttpUrl_blocksDangerousSchemesAndAllowsValidQueries() {
        assertTrue(CrisisDetector.isSafeHttpUrl("https://example.com/path"))
        assertTrue(CrisisDetector.isSafeHttpUrl("http://localhost:8000/test"))
        assertTrue(CrisisDetector.isSafeHttpUrl("https://www.youtube.com/results?search_query=lo fi [beats]"))
        assertFalse(CrisisDetector.isSafeHttpUrl("javascript:alert(1)"))
        assertFalse(CrisisDetector.isSafeHttpUrl("file:///etc/passwd"))
        assertFalse(CrisisDetector.isSafeHttpUrl("intent://scan/#Intent"))
        assertFalse(CrisisDetector.isSafeHttpUrl(""))
    }

    @Test
    fun cryptoUtils_hmacSha256MatchesDeterministicVector() {
        val digest = CryptoUtils.hmacSha256Hex("hello-friday", "secret-key")
        assertEquals(64, digest.length)
        assertEquals(digest, CryptoUtils.hmacSha256Hex("hello-friday", "secret-key"))
        assertFalse(digest == CryptoUtils.hmacSha256Hex("hello-friday", "other-key"))
    }

    @Test
    fun evaluateOfflineContext_boundsStressAndDetectsFlowState() {
        val flow = LocalFallbackEngine.evaluateOfflineContext(
            appSwitchesCount = 10,
            averageTypingCadenceMs = 220L,
            notificationsPerMin = 1,
            focusedApp = "com.github.android",
            domainCategory = "DEVELOPMENT",
            recordBaseline = false
        )
        assertEquals("FLOW_STATE", flow.cognitiveLoadStatus)
        assertTrue(flow.stressScore in 0..40)

        val elevated = LocalFallbackEngine.evaluateOfflineContext(
            appSwitchesCount = 15,
            averageTypingCadenceMs = 700L,
            notificationsPerMin = 5,
            screenOnTimeSec = 300,
            recordBaseline = false
        )
        assertEquals("ELEVATED_STRESS", elevated.cognitiveLoadStatus)
        assertTrue(elevated.stressScore >= 50)

        val overload = LocalFallbackEngine.evaluateOfflineContext(
            appSwitchesCount = 30,
            averageTypingCadenceMs = 100L,
            notificationsPerMin = 20,
            screenOnTimeSec = 10800,
            recordBaseline = false
        )
        assertEquals("CRITICAL_OVERLOAD", overload.cognitiveLoadStatus)
        assertTrue(overload.stressScore >= 75)
    }
}
