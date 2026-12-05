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
