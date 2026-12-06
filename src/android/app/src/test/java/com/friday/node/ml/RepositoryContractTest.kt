package com.friday.node.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RepositoryContractTest {
    private val day = 24 * 60 * 60 * 1000L
    private val min = 60 * 1000L

    private fun sample(id: String, ts: Long, label: Int? = null) =
        MlSample(id, ts, DoubleArray(14), BooleanArray(14) { true }, 0.5, label, label?.let { "checkin" }, false)

    private fun model(v: String, at: Long) = MlModel(v, 2, DoubleArray(224), 0.0, "local", at, null, false)

    @Test
    fun pruneDropsOldUnlabelledAndCapsLabelled() {
        val repo = InMemoryMlRepository()
        val now = 100 * day
        repo.insertSample(sample("old", now - 8 * day))
        repo.insertSample(sample("fresh", now - 1 * day))
        repo.insertSample(sample("oldLabelled", now - 30 * day, label = 1))
        for (i in 0 until MlRepository.MAX_LABELLED) repo.insertSample(sample("l$i", now - day + i, label = 0))
        repo.prune(now)
        val labelled = repo.labelledSamples()
        assertEquals(MlRepository.MAX_LABELLED, labelled.size)
        assertEquals("l0", labelled.first().id)
        assertNull(repo.samplesByIds(listOf("old")).firstOrNull())
        assertNotNull(repo.samplesByIds(listOf("fresh")).firstOrNull())
    }

    @Test
    fun labelOnlyWithinFifteenMinutes() {
        val repo = InMemoryMlRepository()
        val now = 10 * day
        repo.insertSample(sample("stale", now - 16 * min))
        assertNull(repo.labelLatestSample({ 1 }, "checkin", now))
        repo.insertSample(sample("a", now - 10 * min))
        repo.insertSample(sample("b", now - 2 * min))
        val got = repo.labelLatestSample({ 1 }, "checkin", now)
        assertEquals("b", got?.id)
        assertEquals(1, got?.label)
        assertEquals(now, repo.lastLabelTs())
        // Next label goes to the newest *unlabelled* one.
        assertEquals("a", repo.labelLatestSample({ 0 }, "checkin", now)?.id)
    }

    @Test
    fun saveModelKeepsOneActiveAndRemembersPrevious() {
        val repo = InMemoryMlRepository()
        repo.saveModel(model("v1", 1), activate = true)
        repo.saveModel(model("v2", 2), activate = true)
        repo.saveModel(model("v3-candidate", 3), activate = false)
        assertEquals("v2", repo.activeModel()?.version)
        assertEquals("v1", repo.previousModel()?.version)
        repo.clearModels()
        assertNull(repo.activeModel())
    }

    @Test
    fun uploadTracking() {
        val repo = InMemoryMlRepository()
        repo.insertSample(sample("a", 1, label = 1))
        repo.insertSample(sample("b", 2, label = 0))
        assertEquals(listOf("a", "b"), repo.unuploaded(10).map { it.id })
        repo.markUploaded(listOf("a"))
        assertEquals(listOf("b"), repo.unuploaded(10).map { it.id })
    }

    @Test
    fun clearSamplesRemovesAll() {
        val repo = InMemoryMlRepository()
        repo.insertSample(sample("a", 1, label = 1))
        repo.insertSample(sample("b", 2))
        repo.clearSamples()
        assertNull(repo.samplesByIds(listOf("a", "b")).firstOrNull())
    }
}
