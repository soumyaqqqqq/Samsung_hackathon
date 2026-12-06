package com.friday.node.ml

import android.content.Context
import com.friday.node.data.local.RoomDatabase
import kotlin.math.ln

class HubModelUpdate(
    val version: String,
    val specVersion: Int,
    val weights: DoubleArray,
    val bias: Double,
    val holdoutIds: List<String>,
    val trainedUntilTs: Long
)

enum class AcceptResult { ACCEPTED, REJECTED_SPEC, REJECTED_TOO_FEW, REJECTED_WORSE, REJECTED_DUPLICATE }

/** The active on-device model: defaults until the user labels windows or the hub sends a better one. */
class ModelStore(private val repo: MlRepository, private val spec: ModelSpec) {

    @Volatile private var cached: Pair<DoubleArray, Double>? = null

    @Synchronized
    fun activeSnapshot(): Triple<String, DoubleArray, Double> {
        val model = repo.activeModel()?.takeIf { it.specVersion == spec.specVersion && it.weights.size == spec.adapterSize }
        return if (model != null) {
            cached = model.weights to model.bias
            Triple(model.version, model.weights, model.bias)
        } else {
            cached = spec.defaultWeights to spec.defaultBias
            Triple("default", spec.defaultWeights, spec.defaultBias)
        }
    }

    fun activeWeights(): Pair<DoubleArray, Double> = cached ?: synchronized(this) {
        cached ?: (repo.activeModel()?.takeIf { it.specVersion == spec.specVersion && it.weights.size == spec.adapterSize }
            ?.let { it.weights to it.bias } ?: (spec.defaultWeights to spec.defaultBias)).also { cached = it }
    }

    @Synchronized
    fun onLabel(choice: CheckIn.Choice, now: Long): Boolean {
        val last = repo.lastLabelTs()
        if (last != null && now - last < spec.labelIntervalMin * 60_000L) return false
        val sample = repo.labelLatestSample({ CheckIn.labelFor(choice, it.p) }, "checkin", now) ?: return false
        val (w, b) = activeWeights()
        val (nw, nb) = OnlineTrainer.step(w, b, sample.features, sample.label!!, spec)
        save(MlModel("local-$now", spec.specVersion, nw, nb, "local", now, null, true))
        return true
    }

    fun logloss(w: DoubleArray, b: Double, samples: List<MlSample>): Double {
        if (samples.isEmpty()) return 0.0
        return samples.sumOf { s ->
            val p = StressModel.predictP(s.features, w, b, spec).coerceIn(1e-7, 1 - 1e-7)
            if (s.label == 1) -ln(p) else -ln(1 - p)
        } / samples.size
    }

    @Synchronized
    fun considerHubUpdate(update: HubModelUpdate, now: Long): AcceptResult {
        if (update.specVersion != spec.specVersion || update.weights.size != spec.adapterSize ||
            !update.bias.isFinite() || !update.weights.all { it.isFinite() }) return AcceptResult.REJECTED_SPEC
        // A replayed update must not re-activate a model the user has since moved past.
        if (update.version == repo.activeModel()?.version || update.version == repo.previousModel()?.version) {
            return AcceptResult.REJECTED_DUPLICATE
        }
        // Only samples the hub did not train on: its holdout plus anything labelled after its training cut-off.
        val eval = (repo.samplesByIds(update.holdoutIds) + repo.labelledSamples().filter { it.ts > update.trainedUntilTs })
            .filter { it.label != null }.distinctBy { it.id }
        if (eval.size < spec.minAcceptSamples) return AcceptResult.REJECTED_TOO_FEW
        val (w, b) = activeWeights()
        val candidate = logloss(update.weights, update.bias, eval)
        if (!candidate.isFinite() || candidate > logloss(w, b, eval)) return AcceptResult.REJECTED_WORSE
        save(MlModel(update.version, update.specVersion, update.weights, update.bias, "hub", now, candidate, true))
        return AcceptResult.ACCEPTED
    }

    @Synchronized
    fun reset() {
        repo.clearModels()
        repo.clearSamples() // "forgets your check-ins"; the hub copy is removed via ML_RESET

        cached = null
    }

    private fun save(m: MlModel) {
        repo.saveModel(m, activate = true)
        cached = m.weights to m.bias
    }

    companion object {
        @Volatile private var instance: ModelStore? = null

        fun get(context: Context): ModelStore = instance ?: synchronized(this) {
            instance ?: ModelStore(RoomDatabase.getInstance(context).mlRepository, ModelSpec.default()).also { instance = it }
        }
    }
}
