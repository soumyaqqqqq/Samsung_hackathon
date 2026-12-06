package com.friday.node.ml

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

class MlSample(
    val id: String,
    val ts: Long,
    val features: DoubleArray,
    val present: BooleanArray,
    val p: Double,
    val label: Int?,
    val labelSource: String?,
    val uploaded: Boolean
) {
    fun withLabel(label: Int, source: String) = MlSample(id, ts, features, present, p, label, source, uploaded)
}

class MlModel(
    val version: String,
    val specVersion: Int,
    val weights: DoubleArray,
    val bias: Double,
    val source: String, // default | local | hub
    val createdAt: Long,
    val evalLogloss: Double?,
    val active: Boolean
)

/** Storage for on-device training samples and model versions. */
interface MlRepository {
    fun insertSample(s: MlSample)
    /** Labels the newest unlabelled sample from the last [LABEL_WINDOW_MS] with [labelFor] of it; null if none. */
    fun labelLatestSample(labelFor: (MlSample) -> Int, source: String, now: Long): MlSample?
    fun lastLabelTs(): Long?
    fun labelledSamples(): List<MlSample>
    fun samplesByIds(ids: List<String>): List<MlSample>
    fun unuploaded(limit: Int): List<MlSample>
    fun markUploaded(ids: List<String>)
    fun prune(now: Long)
    fun activeModel(): MlModel?
    /** activate=true makes [m] the only active model; the one it replaces becomes [previousModel]. */
    fun saveModel(m: MlModel, activate: Boolean)
    fun previousModel(): MlModel?
    fun clearModels()
    fun clearSamples()
    fun deactivateIncompatibleModels(specVersion: Int) {}

    companion object {
        const val LABEL_WINDOW_MS = 15 * 60 * 1000L
        const val UNLABELLED_TTL_MS = 7 * 24 * 60 * 60 * 1000L
        const val MAX_LABELLED = 5000

        // ml_models.active values: the one previously active is kept so Reset/rollback can find it.
        const val INACTIVE = 0
        const val ACTIVE = 1
        const val PREVIOUS = 2
    }
}

/** SQLite-backed repository over the app's existing friday_local.db (tables created in RoomDatabase v4). */
class SqliteMlRepository(private val db: () -> SQLiteDatabase) : MlRepository {

    companion object {
        const val CREATE_SAMPLES = "CREATE TABLE IF NOT EXISTS ml_samples(id TEXT PRIMARY KEY, ts INTEGER, " +
            "features_json TEXT, missing_mask TEXT, p REAL, label INTEGER, label_source TEXT, uploaded INTEGER DEFAULT 0)"
        const val CREATE_MODELS = "CREATE TABLE IF NOT EXISTS ml_models(version TEXT PRIMARY KEY, spec_version INTEGER, " +
            "weights_json TEXT, source TEXT, created_at INTEGER, eval_logloss REAL, active INTEGER DEFAULT 0)"
        private const val SAMPLE_COLS = "id, ts, features_json, missing_mask, p, label, label_source, uploaded"
        private const val MODEL_COLS = "version, spec_version, weights_json, source, created_at, eval_logloss, active"
    }

    private fun Cursor.toSample(): MlSample {
        val f = JSONArray(getString(2))
        val m = JSONArray(getString(3))
        return MlSample(
            getString(0), getLong(1), DoubleArray(f.length()) { f.getDouble(it) },
            BooleanArray(m.length()) { m.getBoolean(it) }, getDouble(4),
            if (isNull(5)) null else getInt(5),
            if (isNull(6)) null else getString(6),
            getInt(7) == 1
        )
    }

    private fun Cursor.toModel(): MlModel {
        val o = JSONObject(getString(2))
        val w = o.getJSONArray("w")
        return MlModel(
            getString(0), getInt(1), DoubleArray(w.length()) { w.getDouble(it) }, o.getDouble("b"),
            getString(3), getLong(4), if (isNull(5)) null else getDouble(5), getInt(6) == MlRepository.ACTIVE
        )
    }

    private fun samples(where: String, args: Array<String>, suffix: String = "ORDER BY ts ASC"): List<MlSample> =
        db().rawQuery("SELECT $SAMPLE_COLS FROM ml_samples WHERE $where $suffix", args).use { c ->
            buildList { while (c.moveToNext()) add(c.toSample()) }
        }

    private fun model(where: String): MlModel? =
        db().rawQuery("SELECT $MODEL_COLS FROM ml_models WHERE $where ORDER BY created_at DESC LIMIT 1", null).use { c ->
            if (c.moveToFirst()) c.toModel() else null
        }

    @Synchronized
    override fun insertSample(s: MlSample) {
        db().insertWithOnConflict("ml_samples", null, ContentValues().apply {
            put("id", s.id); put("ts", s.ts)
            put("features_json", JSONArray(s.features.toList()).toString())
            put("missing_mask", JSONArray(s.present.toList()).toString())
            put("p", s.p); s.label?.let { put("label", it) }; put("label_source", s.labelSource)
            put("uploaded", if (s.uploaded) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    override fun labelLatestSample(labelFor: (MlSample) -> Int, source: String, now: Long): MlSample? {
        val s = samples("label IS NULL AND ts >= ?", arrayOf((now - MlRepository.LABEL_WINDOW_MS).toString()),
            "ORDER BY ts DESC LIMIT 1").firstOrNull() ?: return null
        val label = labelFor(s)
        db().update("ml_samples", ContentValues().apply {
            put("label", label); put("label_source", source)
        }, "id = ?", arrayOf(s.id))
        lastLabel = now
        return s.withLabel(label, source)
    }

    // Label time is session state for the check-in prompt cadence; persisting it is not needed.
    @Volatile private var lastLabel: Long? = null
    override fun lastLabelTs(): Long? = lastLabel

    override fun labelledSamples() = samples("label IS NOT NULL", emptyArray())

    override fun samplesByIds(ids: List<String>): List<MlSample> =
        ids.chunked(500).flatMap { chunk -> samples("id IN (${chunk.joinToString { "?" }})", chunk.toTypedArray()) }

    override fun unuploaded(limit: Int) = samples("label IS NOT NULL AND uploaded = 0", emptyArray(), "ORDER BY ts ASC LIMIT $limit")

    @Synchronized
    override fun markUploaded(ids: List<String>) {
        ids.chunked(500).forEach { chunk ->
            db().execSQL("UPDATE ml_samples SET uploaded = 1 WHERE id IN (${chunk.joinToString { "?" }})", chunk.toTypedArray())
        }
    }

    @Synchronized
    override fun prune(now: Long) {
        db().delete("ml_samples", "label IS NULL AND ts < ?", arrayOf((now - MlRepository.UNLABELLED_TTL_MS).toString()))
        db().execSQL(
            "DELETE FROM ml_samples WHERE label IS NOT NULL AND id NOT IN " +
                "(SELECT id FROM ml_samples WHERE label IS NOT NULL ORDER BY ts DESC LIMIT ${MlRepository.MAX_LABELLED})"
        )
    }

    override fun activeModel() = model("active = ${MlRepository.ACTIVE}")
    override fun previousModel() = model("active = ${MlRepository.PREVIOUS}")

    @Synchronized
    override fun saveModel(m: MlModel, activate: Boolean) {
        val d = db()
        d.beginTransaction()
        try {
            if (activate) {
                d.execSQL("UPDATE ml_models SET active = ${MlRepository.INACTIVE} WHERE active = ${MlRepository.PREVIOUS}")
                d.execSQL("UPDATE ml_models SET active = ${MlRepository.PREVIOUS} WHERE active = ${MlRepository.ACTIVE}")
            }
            d.insertWithOnConflict("ml_models", null, ContentValues().apply {
                put("version", m.version); put("spec_version", m.specVersion)
                put("weights_json", JSONObject().put("w", JSONArray(m.weights.toList())).put("b", m.bias).toString())
                put("source", m.source); put("created_at", m.createdAt); put("eval_logloss", m.evalLogloss)
                put("active", if (activate) MlRepository.ACTIVE else MlRepository.INACTIVE)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    @Synchronized
    override fun clearModels() { db().delete("ml_models", null, null) }

    @Synchronized
    override fun clearSamples() {
        db().delete("ml_samples", null, null)
        lastLabel = null
    }

    @Synchronized
    override fun deactivateIncompatibleModels(specVersion: Int) {
        db().execSQL(
            "UPDATE ml_models SET active = ${MlRepository.INACTIVE} WHERE spec_version != ?",
            arrayOf(specVersion.toString())
        )
    }
}
