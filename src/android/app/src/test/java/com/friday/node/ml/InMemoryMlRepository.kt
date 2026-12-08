package com.friday.node.ml

/** Test double with the same contract as SqliteMlRepository (RepositoryContractTest). */
class InMemoryMlRepository : MlRepository {
    private val samples = linkedMapOf<String, MlSample>()
    private val models = linkedMapOf<String, Pair<MlModel, Int>>()
    private var lastLabel: Long? = null

    override fun insertSample(s: MlSample) { samples[s.id] = s }

    override fun labelLatestSample(labelFor: (MlSample) -> Int, source: String, now: Long): MlSample? {
        val s = samples.values.filter { it.label == null && it.ts >= now - MlRepository.LABEL_WINDOW_MS }
            .maxByOrNull { it.ts } ?: return null
        return s.withLabel(labelFor(s), source).also { samples[s.id] = it; lastLabel = now }
    }

    override fun lastLabelTs() = lastLabel
    override fun labelledSamples() = samples.values.filter { it.label != null }.sortedBy { it.ts }
    override fun samplesByIds(ids: List<String>) = ids.mapNotNull { samples[it] }.sortedBy { it.ts }
    override fun unuploaded(limit: Int) = labelledSamples().filter { !it.uploaded }.take(limit)

    override fun markUploaded(ids: List<String>) {
        ids.forEach { id -> samples[id]?.let { s ->
            samples[id] = MlSample(s.id, s.ts, s.features, s.present, s.p, s.label, s.labelSource, true)
        } }
    }

    override fun prune(now: Long) {
        samples.values.removeAll { it.label == null && it.ts < now - MlRepository.UNLABELLED_TTL_MS }
        val keep = labelledSamples().takeLast(MlRepository.MAX_LABELLED).map { it.id }.toSet()
        samples.values.removeAll { it.label != null && it.id !in keep }
    }

    private fun with(state: Int) = models.values.filter { it.second == state }.maxByOrNull { it.first.createdAt }?.first

    override fun activeModel() = with(MlRepository.ACTIVE)
    override fun previousModel() = with(MlRepository.PREVIOUS)

    override fun saveModel(m: MlModel, activate: Boolean) {
        if (activate) {
            models.replaceAll { _, (mm, st) ->
                mm to when (st) {
                    MlRepository.ACTIVE -> MlRepository.PREVIOUS
                    MlRepository.PREVIOUS -> MlRepository.INACTIVE
                    else -> st
                }
            }
        }
        models[m.version] = m to (if (activate) MlRepository.ACTIVE else MlRepository.INACTIVE)
    }

    override fun clearModels() = models.clear()
    override fun clearSamples() = samples.clear()
}
