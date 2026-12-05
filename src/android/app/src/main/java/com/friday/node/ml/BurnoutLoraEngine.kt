package com.friday.node.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.friday.node.utils.CryptoUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class BurnoutPrediction(
    val scorePct: Int,
    val rawScore: Float,
    val source: String
)

/**
 * On-device RoBERTa-Burnout-LoRA neural inference engine backed by ONNX Runtime.
 *
 * Looks for the quantized INT8 model in filesDir/models/ (synced from the authenticated hub) or
 * an optional bundled asset, tokenizes sanitized telemetry + local text via RobertaTokenizer,
 * and outputs a burnout risk score in [0, 100] without ever sending notification text off-device.
 */
object BurnoutLoraEngine {
    private const val TAG = "BurnoutLoraEngine"
    private const val MODEL_FILENAME = "friday_burnout_roberta_lora.onnx"
    private const val PREFS = "friday_ml_onnx"
    private const val PREF_SHA = "roberta_lora_sha256"

    private val lock = Any()
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var tokenizer: RobertaTokenizer? = null
    @Volatile private var loadedPath: String? = null
    @Volatile private var syncInFlight = false

    private val downloadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun formatTelemetryPrompt(
        appName: String,
        hour: Int,
        sessionMinutes: Int,
        notificationsCount: Int,
        typingCadenceMs: Long,
        text: String
    ): String {
        val cleanApp = appName.ifBlank { "Phone" }.take(32)
        val wpm = if (typingCadenceMs in 10..3000) (12_000L / typingCadenceMs).coerceIn(10, 120).toInt() else 0
        val cleanText = text.replace('\n', ' ').trim().take(240)
        return "[APP] $cleanApp [HOUR] ${hour.toString().padStart(2, '0')} " +
            "[SESSION_MIN] ${sessionMinutes.coerceAtLeast(1)} [NOTIF] ${notificationsCount.coerceAtLeast(0)} " +
            "[WPM] $wpm [ERRORS] 0 [TEXT] $cleanText"
    }

    fun isModelAvailable(context: Context): Boolean = resolveModelFile(context) != null || hasBundledAsset(context)

    private fun modelFile(context: Context): File = File(File(context.filesDir, "models"), MODEL_FILENAME)

    private fun resolveModelFile(context: Context): File? {
        val f = modelFile(context)
        return if (f.isFile && f.length() > 1_000_000L) f else null
    }

    private fun hasBundledAsset(context: Context): Boolean = try {
        context.assets.open(MODEL_FILENAME).use { true }
    } catch (_: Exception) {
        false
    }

    private fun ensureSession(context: Context): Pair<OrtSession, RobertaTokenizer>? = synchronized(lock) {
        val tok = tokenizer ?: RobertaTokenizer.fromAssets(context.assets).also { tokenizer = it }
        val file = resolveModelFile(context)
        if (file != null) {
            if (ortSession != null && loadedPath == file.absolutePath) return ortSession!! to tok
            ortSession?.close()
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            val session = env.createSession(file.absolutePath, OrtSession.SessionOptions())
            ortSession = session
            loadedPath = file.absolutePath
            return session to tok
        }
        if (hasBundledAsset(context)) {
            if (ortSession != null && loadedPath == "asset://$MODEL_FILENAME") return ortSession!! to tok
            ortSession?.close()
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            val bytes = context.assets.open(MODEL_FILENAME).use { it.readBytes() }
            val session = env.createSession(bytes, OrtSession.SessionOptions())
            ortSession = session
            loadedPath = "asset://$MODEL_FILENAME"
            return session to tok
        }
        null
    }

    suspend fun predictBurnout(context: Context, prompt: String): BurnoutPrediction? = withContext(Dispatchers.Default) {
        try {
            val (session, tok) = ensureSession(context) ?: return@withContext null
            val env = ortEnv ?: return@withContext null
            val enc = tok.encode(prompt)
            val shape = longArrayOf(1L, tok.maxLength.toLong())
            val idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(enc.inputIds), shape)
            val maskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(enc.attentionMask), shape)
            idsTensor.use { ids ->
                maskTensor.use { mask ->
                    session.run(mapOf("input_ids" to ids, "attention_mask" to mask)).use { res ->
                        val raw = res[0].value
                        val logit = when (raw) {
                            is Array<*> -> (raw.firstOrNull() as? FloatArray)?.firstOrNull() ?: 0f
                            is FloatArray -> raw.firstOrNull() ?: 0f
                            else -> 0f
                        }
                        val clamped = logit.coerceIn(0f, 1f)
                        BurnoutPrediction(
                            scorePct = (clamped * 100f).roundToInt().coerceIn(0, 100),
                            rawScore = clamped,
                            source = "RoBERTa-LoRA INT8"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RoBERTa-LoRA ONNX inference failed: ${e.message}")
            null
        }
    }

    suspend fun syncFromHubIfNeeded(context: Context, baseHttpUrl: String): Boolean = withContext(Dispatchers.IO) {
        if (syncInFlight) return@withContext false
        syncInFlight = true
        try {
            val (authTs, authSig) = CryptoUtils.signAuthHeaders(context)
            val metaReq = Request.Builder()
                .url("$baseHttpUrl/api/models/roberta-burnout-lora.meta")
                .header("ngrok-skip-browser-warning", "true")
                .header("X-Friday-Timestamp", authTs)
                .header("X-Friday-Signature", authSig)
                .get()
                .build()

            val expectedSha: String? = downloadClient.newCall(metaReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val obj = JSONObject(resp.body?.string() ?: "{}")
                if (!obj.optBoolean("available", false)) return@withContext false
                obj.optString("sha256", "").ifBlank { null }
            }

            val dest = modelFile(context)
            val savedSha = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_SHA, null)
            if (dest.isFile && dest.length() > 1_000_000L && expectedSha != null && expectedSha == savedSha) {
                return@withContext true
            }

            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "$MODEL_FILENAME.part")
            val (dlTs, dlSig) = CryptoUtils.signAuthHeaders(context)
            val dlReq = Request.Builder()
                .url("$baseHttpUrl/api/models/roberta-burnout-lora.onnx")
                .header("ngrok-skip-browser-warning", "true")
                .header("X-Friday-Timestamp", dlTs)
                .header("X-Friday-Signature", dlSig)
                .get()
                .build()

            val digest = MessageDigest.getInstance("SHA-256")
            downloadClient.newCall(dlReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val stream = resp.body?.byteStream() ?: return@withContext false
                tmp.outputStream().use { out ->
                    val buf = ByteArray(65_536)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        digest.update(buf, 0, read)
                        out.write(buf, 0, read)
                    }
                }
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha != null && !actualSha.equals(expectedSha, ignoreCase = true)) {
                tmp.delete()
                Log.w(TAG, "SHA-256 mismatch on downloaded RoBERTa-LoRA ONNX model")
                return@withContext false
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(PREF_SHA, actualSha).apply()
            synchronized(lock) {
                ortSession?.close()
                ortSession = null
                loadedPath = null
            }
            Log.i(TAG, "Synced RoBERTa-Burnout-LoRA INT8 ONNX (${dest.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "RoBERTa-LoRA hub sync skipped: ${e.message}")
            false
        } finally {
            syncInFlight = false
        }
    }

    fun release() {
        synchronized(lock) {
            try {
                ortSession?.close()
            } catch (_: Exception) {
            }
            ortSession = null
            loadedPath = null
        }
    }
}
