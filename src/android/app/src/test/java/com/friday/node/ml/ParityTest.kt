package com.friday.node.ml

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Kotlin must reproduce the Python reference model case-for-case (src/shared/ml_parity_cases.json). */
class ParityTest {

    @Test
    fun kotlinMatchesPythonOnEveryCase() {
        val spec = TestSpec.spec
        val cases = JSONArray(File("../../shared/ml_parity_cases.json").readText())
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val input = TestSpec.inputFrom(case.getJSONObject("input"))
            val exp = case.getJSONObject("expected")
            val got = StressModel.assess(input, spec)
            val where = "case $i ${case.getJSONObject("input")}"
            assertEquals(where, exp.getDouble("p"), got.p, 1e-6)
            assertEquals(where, exp.getInt("score"), got.score)
            assertEquals(where, exp.getString("band"), got.band)
            assertEquals(where, exp.getString("status"), got.status)
            assertEquals(where, exp.getInt("confidence"), got.confidence)
            assertEquals(where, exp.getBoolean("learning"), got.learning)
            val f = exp.getJSONArray("features")
            val pr = exp.getJSONArray("present")
            for (k in 0 until f.length()) {
                assertEquals("$where feature $k", f.getDouble(k), got.features.values[k], 1e-6)
                assertEquals("$where present $k", pr.getBoolean(k), got.features.present[k])
            }
        }
    }
}

object TestSpec {
    val spec: ModelSpec by lazy { ModelSpec.fromJson(File("../../shared/friday_model_spec.json").readText()) }

    fun inputFrom(o: JSONObject): FeatureInput {
        val b = o.getJSONObject("baselines")
        val baselines = b.keys().asSequence().associateWith { k ->
            val a = b.getJSONArray(k)
            Baseline(a.getDouble(0), a.getDouble(1), a.getLong(2))
        }
        return FeatureInput(
            appSwitches = o.getInt("app_switches"),
            notifications = o.getInt("notifications"),
            typingCadenceMs = o.getLong("typing_cadence_ms"),
            screenOnSec = o.getInt("screen_on_sec"),
            hour = o.getInt("hour"),
            focusedApp = if (o.isNull("focused_app")) null else o.getString("focused_app"),
            domainCategory = if (o.isNull("domain_category")) null else o.getString("domain_category"),
            baselines = baselines
        )
    }
}
