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
    private fun labelled(repo: InMemoryMlRepository, ids: List<String>, startTs: Long) =
        ids.forEachIndexed { i, id ->
            val y = i % 2
            val x = DoubleArray(14).also {
                it[3] = if (y == 1) 1.0 else 0.0
                it[4] = if (y == 1) 1.0 else 0.0
            }
            repo.insertSample(MlSample(id, startTs + i, x, BooleanArray(14) { true }, 0.5, y, "checkin", false))
        }

    private fun trainedAdapter(positiveLabels: Boolean): Pair<DoubleArray, Double> {
        var w = spec.defaultWeights.copyOf()
        var b = spec.defaultBias
        val xHigh = DoubleArray(14).also { it[3] = 1.0; it[4] = 1.0 }
        val xLow = DoubleArray(14)
        repeat(25) {
            OnlineTrainer.step(w, b, xHigh, if (positiveLabels) 1 else 0, spec).let { (nw, nb) -> w = nw; b = nb }
            OnlineTrainer.step(w, b, xLow, if (positiveLabels) 0 else 1, spec).let { (nw, nb) -> w = nw; b = nb }
        }
        return w to b
    }

    private fun update(
        adapter: Pair<DoubleArray, Double>,
        holdout: List<String>,
        until: Long = 0L,
        specVer: Int = this.spec.specVersion
    ) = HubModelUpdate("hub-x", specVer, adapter.first, adapter.second, holdout, until)

    @Test
    fun rejectsSpecMismatch() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        assertEquals(AcceptResult.REJECTED_SPEC, ModelStore(repo, spec).considerHubUpdate(update(trainedAdapter(true), (0 until 6).map { "h$it" }, specVer = 999), 0))
    }

    @Test
    fun rejectsTooFew() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 4).map { "h$it" }, 100)
        assertEquals(AcceptResult.REJECTED_TOO_FEW, ModelStore(repo, spec).considerHubUpdate(update(trainedAdapter(true), (0 until 4).map { "h$it" }, until = 1000), 0))
    }

    @Test
    fun acceptsBetter() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val store = ModelStore(repo, spec)
        val good = trainedAdapter(true)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(good, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals("hub", repo.activeModel()?.source)
        assertArrayEquals(good.first, store.activeWeights().first, 0.0)
    }

    @Test
    fun rejectsWorse() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val good = trainedAdapter(true)
        val bad = trainedAdapter(false)
        repo.saveModel(MlModel("local-1", spec.specVersion, good.first, good.second, "local", 1, null, false), activate = true)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.REJECTED_WORSE, store.considerHubUpdate(update(bad, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals("local-1", repo.activeModel()?.version)
    }

    @Test
    fun excludesSamplesNotInHoldoutOrNewer() {
        val repo = InMemoryMlRepository()
        (0 until 6).forEach { i ->
            val y = 1 - i % 2
            val x = DoubleArray(14).also { it[3] = if (i % 2 == 1) 1.0 else 0.0; it[4] = it[3] }
            repo.insertSample(MlSample("old$i", 10L + i, x, BooleanArray(14) { true }, 0.5, y, "checkin", false))
        }
        labelled(repo, listOf("h0", "h1", "h2"), 100)
        labelled(repo, listOf("n0", "n1", "n2", "n3"), 2000)
        val store = ModelStore(repo, spec)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(trainedAdapter(true), listOf("h0", "h1", "h2"), until = 1000), 0))
    }

    @Test
    fun rejectsNonFiniteUpdate() {
        val repo = InMemoryMlRepository()
        labelled(repo, (0 until 6).map { "h$it" }, 100)
        val store = ModelStore(repo, spec)
        val nanW = spec.defaultWeights.copyOf().also { it[0] = Double.NaN }
        val bad = HubModelUpdate("hub-nan", spec.specVersion, nanW, 0.0, (0 until 6).map { "h$it" }, 1000)
        assertEquals(AcceptResult.REJECTED_SPEC, store.considerHubUpdate(bad, 0))
        val inf = HubModelUpdate("hub-inf", spec.specVersion, spec.defaultWeights, Double.POSITIVE_INFINITY, (0 until 6).map { "h$it" }, 1000)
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
        val good = trainedAdapter(true)
        assertEquals(AcceptResult.ACCEPTED, store.considerHubUpdate(update(good, (0 until 6).map { "h$it" }, until = 1000), 0))
        assertEquals(AcceptResult.REJECTED_DUPLICATE, store.considerHubUpdate(update(good, (0 until 6).map { "h$it" }, until = 1000), 0))
    }

    @Test
    fun activeSnapshotFallsBackToDefaultOnIncompatibleSpecVersion() {
        val repo = InMemoryMlRepository()
        repo.saveModel(MlModel("old-v1", 1, DoubleArray(14) { 1.0 }, 0.0, "local", 1L, null, true), activate = true)
        val store = ModelStore(repo, spec)
        val (ver, w, b) = store.activeSnapshot()
        assertEquals("default", ver)
        assertArrayEquals(spec.defaultWeights, w, 0.0)
        assertEquals(spec.defaultBias, b, 0.0)
    }
}
