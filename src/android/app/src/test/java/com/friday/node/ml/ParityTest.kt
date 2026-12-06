package com.friday.node.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Kotlin must reproduce the Python reference model case-for-case (MLP + LoRA + RoBERTa BPE). */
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

    @Test
    fun kotlinLoraBackpropMatchesPyTorchOnTwoSteps() {
        val spec = TestSpec.spec
        val o = JSONObject(File("../../shared/ml_lora_step_parity.json").readText())
        val fArr = o.getJSONArray("features")
        val x = DoubleArray(fArr.length()) { fArr.getDouble(it) }

        val (w1, b1) = OnlineTrainer.step(spec.defaultWeights, spec.defaultBias, x, 1, spec)
        val exp1 = o.getJSONArray("after_step1_weights")
        for (i in w1.indices) assertEquals("step1 w[$i]", exp1.getDouble(i), w1[i], 1e-6)
        assertEquals(o.getDouble("after_step1_bias"), b1, 1e-6)

        val (w2, b2) = OnlineTrainer.step(w1, b1, x, 1, spec)
        val exp2 = o.getJSONArray("after_step2_weights")
        for (i in w2.indices) assertEquals("step2 w[$i]", exp2.getDouble(i), w2[i], 1e-6)
        assertEquals(o.getDouble("after_step2_bias"), b2, 1e-6)
    }

    @Test
    fun kotlinRobertaTokenizerMatchesHuggingFace() {
        val assetDir = File("src/main/assets/roberta_tokenizer")
        val tokenizer = RobertaTokenizer.fromStreams(
            File(assetDir, "vocab.json").inputStream(),
            File(assetDir, "merges.txt").inputStream()
        )
        val cases = JSONArray(File("../../shared/roberta_tokenizer_cases.json").readText())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val arr = c.getJSONArray("input_ids")
            val expected = IntArray(arr.length()) { arr.getInt(it) }
            val actual = tokenizer.encode(c.getString("text")).unpaddedIds
            assertArrayEquals("tokenizer case $i: ${c.getString("text")}", expected, actual)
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
