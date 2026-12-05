package com.friday.node.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelStoreTest {
    private val spec = TestSpec.spec
    private val min = 60_000L

    private fun storeWithSample(now: Long): Pair<ModelStore, InMemoryMlRepository> {
        val repo = InMemoryMlRepository()
        repo.insertSample(MlSample("s1", now - min, DoubleArray(14) { 0.5 }, BooleanArray(14) { true }, 0.4, null, null, false))
        return ModelStore(repo, spec) to repo
    }

    @Test
    fun labelRateLimited() {
        val now = 1_000_000_000L
        val (store, repo) = storeWithSample(now)
        assertTrue(store.onLabel(CheckIn.Choice.MORE_STRESSED, now))
        repo.insertSample(MlSample("s2", now + min, DoubleArray(14), BooleanArray(14) { true }, 0.4, null, null, false))
        assertFalse(store.onLabel(CheckIn.Choice.MORE_STRESSED, now + 2 * min))
        assertTrue(store.onLabel(CheckIn.Choice.MORE_STRESSED, now + 16 * min))
    }

    @Test
    fun noSampleMeansNoLabel() {
        assertFalse(ModelStore(InMemoryMlRepository(), spec).onLabel(CheckIn.Choice.CALMER, 5L))
    }

    @Test
    fun labelUpdatesActiveModel() {
        val now = 1_000_000_000L
        val (store, repo) = storeWithSample(now)
        store.onLabel(CheckIn.Choice.MORE_STRESSED, now)
        val (w, _) = store.activeWeights()
        assertFalse(w.contentEquals(spec.defaultWeights))
        assertEquals("local", repo.activeModel()?.source)
    }

    @Test
    fun resetReturnsDefaults() {
        val now = 1_000_000_000L
        val (store, _) = storeWithSample(now)
        store.onLabel(CheckIn.Choice.MORE_STRESSED, now)
        store.reset()
        val (w, b) = store.activeWeights()
        assertArrayEquals(spec.defaultWeights, w, 0.0)
        assertEquals(spec.defaultBias, b, 0.0)
    }

    // ── considerHubUpdate ──
    // Labelled samples: y = 1 iff x[3] high. "good" weights separate them, "bad" weights invert them.
    private fun labelled(repo: InMemoryMlRepository, ids: List<String>, startTs: Long) =
        ids.forEachIndexed { i, id ->
            val y = i % 2
            val x = DoubleArray(14).also { it[3] = if (y == 1) 1.0 else 0.0 }
            repo.insertSample(MlSample(id, startTs + i, x, BooleanArray(14) { true }, 0.5, y, "checkin", false))
        }

    private fun weights(w3: Double) = DoubleArray(14).also { it[3] = w3 }
    private fun update(w3: Double, b: Double, holdout: List<String>, until: Long = 0L, spec: Int = this.spec.specVersion) =
        HubModelUpdate("hub-x", spec, weights(w3), b, holdout, until)

    @Test
    fun rejectsSpecMismatch() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        assertEquals(AcceptResult.REJECTED_SPEC, ModelStore(repo, spec).considerHubUpdate(update(6.0, -3.0, (0 until 6).map { "h$it" }, spec = 999), 0))
    }

    @Test
    fun rejectsTooFew() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 4).map { "h$it" }, 100)
        assertEquals(AcceptResult.REJECTED_TOO_FEW, ModelStore(repo, spec).considerHubUpdate(update(6.0, -3.0, (0 until 4).map { "h$it" }, until = 1000), 0))
    }

    @Test
    fun acceptsBetter() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(6.0, -3.0, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals("hub", repo.activeModel()?.source)
        assertEquals(6.0, store.activeWeights().first[3], 0.0)
    }

    @Test
    fun rejectsWorse() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        repo.saveModel(MlModel("local-1", spec.specVersion, weights(6.0), -3.0, "local", 1, null, false), activate = true)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.REJECTED_WORSE, store.considerHubUpdate(update(-6.0, 3.0, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals("local-1", repo.activeModel()?.version)
    }

    @Test
    fun excludesSamplesNotInHoldoutOrNewer() {
        val repo = InMemoryMlRepository()
        // 6 old training samples where the *bad* weights would look good (labels inverted), not in the holdout.
        (0 until 6).forEach { i ->
            val y = 1 - i % 2
            val x = DoubleArray(14).also { it[3] = if (i % 2 == 1) 1.0 else 0.0 }
            repo.insertSample(MlSample("old$i", 10L + i, x, BooleanArray(14) { true }, 0.5, y, "checkin", false))
        }
        // 3 holdout + 3 newer-than-training samples where the good weights win.
        labelled(repo, listOf("h0", "h1", "h2"), 100)
        labelled(repo, listOf("n0", "n1", "n2", "n3"), 2000)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(6.0, -3.0, listOf("h0", "h1", "h2"), until = 1000), 0))
    }

    @Test
    fun rejectsNonFiniteUpdate() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val store = ModelStore(repo, spec)
        val bad = HubModelUpdate("hub-nan", spec.specVersion, weights(Double.NaN), 0.0, (0 until 6).map { "h$it" }, 1000)
        assertEquals(AcceptResult.REJECTED_SPEC, store.considerHubUpdate(bad, 0))
        val inf = HubModelUpdate("hub-inf", spec.specVersion, weights(1.0), Double.POSITIVE_INFINITY, (0 until 6).map { "h$it" }, 1000)
        assertEquals(AcceptResult.REJECTED_SPEC, store.considerHubUpdate(inf, 0))
    }

    @Test
    fun aboutRightUsesTheLabelledSamplesOwnScore() {
        val now = 1_000_000_000L
        val repo = InMemoryMlRepository()
        repo.insertSample(MlSample("low", now - min, DoubleArray(14), BooleanArray(14) { true }, 0.2, null, null, false))
        ModelStore(repo, spec).onLabel(CheckIn.Choice.ABOUT_RIGHT, now)
        assertEquals(0, repo.samplesByIds(listOf("low")).single().label)
    }

    @Test
    fun resetForgetsCheckIns() {
        val now = 1_000_000_000L
        val (store, repo) = storeWithSample(now)
        store.onLabel(CheckIn.Choice.MORE_STRESSED, now)
        store.reset()
        assertTrue(repo.labelledSamples().isEmpty())
    }

    @Test
    fun ignoresReplayedActiveVersion() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(6.0, -3.0, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals(AcceptResult.REJECTED_DUPLICATE, store.considerHubUpdate(update(6.0, -3.0, (0 until 6).map { "h$it" }, until = 1000), 0))
    }
}
