package com.friday.node

import com.friday.node.utils.CryptoUtils
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The hub re-serialises with Python json.dumps (float repr); signatures only match if we format the same way. */
class CanonicalJsonFloatTest {
    @Test
    fun floatsMatchPythonRepr() {
        val v = listOf(6.123233995736766E-17, 5.0E-4, 1.0E-7, 1.0E-5, -0.0, 0.0, 1.0, 100.0, -1.8369701987210297E-16, 0.1, 1.0E16, 12345.678)
        // Expected strings are Python 3 repr() of the same doubles.
        val expected = "[6.123233995736766e-17,0.0005,1e-07,1e-05,-0.0,0.0,1.0,100.0,-1.8369701987210297e-16,0.1,1e+16,12345.678]"
        assertEquals("{\"a\":$expected}", CryptoUtils.canonicalJson(JSONObject().put("a", JSONArray(v))))
    }

    @Test
    fun integersUnchanged() {
        assertEquals("{\"n\":42}", CryptoUtils.canonicalJson(JSONObject().put("n", 42)))
    }
}

class HubMessageSignatureTest {
    // Signed by Python json.dumps(sort_keys, compact) + HMAC with the default secret.
    private val hubSigned = """{"type":"MODEL_UPDATE","version":"hub-d1-1","spec_version":1,"weights":[0.0005,1e-05,-1.5],"bias":-0.25,"holdout_ids":["a","b"],"trained_until_ts":1700000000000,"hmac_signature":"d7dc02459b62ed42c080194d0688d99194189694e8c304c65a5bb183343150a0"}"""

    @Test
    fun acceptsHubSignature() = org.junit.Assert.assertTrue(CryptoUtils.verifyHubMessage(JSONObject(hubSigned), null))

    @Test
    fun rejectsTamperedOrUnsigned() {
        org.junit.Assert.assertFalse(CryptoUtils.verifyHubMessage(JSONObject(hubSigned).put("bias", 3.0), null))
        org.junit.Assert.assertFalse(CryptoUtils.verifyHubMessage(JSONObject(hubSigned).apply { remove("hmac_signature") }, null))
    }

    @Test
    fun signPayloadAddsFreshTimestamp() {
        val now = System.currentTimeMillis() / 1000
        val signed1 = CryptoUtils.signPayload(JSONObject().put("type", "feedback"), null)
        val signed2 = CryptoUtils.signPayload(JSONObject().put("type", "feedback"), null)
        org.junit.Assert.assertTrue(kotlin.math.abs(signed1.getLong("sig_ts") - now) <= 5)
        org.junit.Assert.assertTrue(signed1.getString("sig_nonce").isNotEmpty())
        org.junit.Assert.assertNotEquals(signed1.getString("sig_nonce"), signed2.getString("sig_nonce"))
        org.junit.Assert.assertNotEquals(signed1.getString("hmac_signature"), signed2.getString("hmac_signature"))
    }

    @Test
    fun acceptsNonAsciiHubSignature() {
        val msg = """{"type":"MODEL_UPDATE","version":"hub-\u00e9","spec_version":1,"weights":[0.5],"bias":0.0,"holdout_ids":[],"trained_until_ts":1,"hmac_signature":"5510e65d8890381d6433a38b36b288b1ff2747ad8d2bf2ca1a505b4cda5b78cc"}"""
        org.junit.Assert.assertTrue(CryptoUtils.verifyHubMessage(JSONObject(msg), null))
    }

    @Test
    fun signsWithHubClock() {
        val nowMs = System.currentTimeMillis()
        try {
            CryptoUtils.updateHubClock(hubEpochMs = nowMs + 600_000, localEpochMs = nowMs)
            val signed = CryptoUtils.signPayload(JSONObject().put("type", "feedback"), null)
            org.junit.Assert.assertTrue(kotlin.math.abs(signed.getLong("sig_ts") - (nowMs / 1000 + 600)) <= 5)
            val (headerTs, _) = CryptoUtils.signAuthHeaders(null)
            org.junit.Assert.assertTrue(kotlin.math.abs(headerTs.toLong() - (nowMs / 1000 + 600)) <= 5)
        } finally {
            CryptoUtils.updateHubClock(nowMs, nowMs)
        }
    }
}
