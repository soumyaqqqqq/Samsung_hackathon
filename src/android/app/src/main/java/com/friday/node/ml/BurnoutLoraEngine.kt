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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.roundToInt

data class BurnoutPrediction(
    val scorePct: Int,
    val rawScore: Float,
    val source: String
)

/**
 * On-device RoBERTa-Burnout-LoRA neural inference engine backed by ONNX Runtime.
 *
 * Uses a ReentrantReadWriteLock so concurrent OrtSession.run() calls never race with session swap
 * or close/release(). Synchronizes quantized INT8 ONNX weights from the authenticated hub only when
 * both the HMAC signature and mandatory SHA-256 checksum validate.
 */
object BurnoutLoraEngine {
    private const val TAG = "BurnoutLoraEngine"
    private const val MODEL_FILENAME = "friday_burnout_roberta_lora.onnx"
    private const val PREFS = "friday_ml_onnx"
    private const val PREF_SHA = "roberta_lora_sha256"
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    private val rwLock = ReentrantReadWriteLock()
    private val syncInFlight = AtomicBoolean(false)

    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var tokenizer: RobertaTokenizer? = null
    @Volatile private var loadedPath: String? = null

    private val downloadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    internal fun safeTruncate(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        val end = if (maxChars > 0 && Character.isHighSurrogate(s[maxChars - 1])) maxChars - 1 else maxChars
        return s.substring(0, end)
    }

    fun formatTelemetryPrompt(
        appName: String,
        hour: Int,
        sessionMinutes: Int,
        notificationsCount: Int,
        typingCadenceMs: Long,
        text: String,
        errors: Int = 0
    ): String {
        val cleanApp = safeTruncate(appName.ifBlank { "Phone" }, 32)
        val wpm = if (typingCadenceMs in 10..3000) (12_000L / typingCadenceMs).coerceIn(10, 120).toInt() else 0
        val cleanText = safeTruncate(text.replace('\n', ' ').trim(), 240)
        return "[APP] $cleanApp [HOUR] ${hour.coerceIn(0, 23).toString().padStart(2, '0')} " +
            "[SESSION_MIN] ${sessionMinutes.coerceAtLeast(1)} [NOTIF] ${notificationsCount.coerceAtLeast(0)} " +
            "[WPM] $wpm [ERRORS] ${errors.coerceAtLeast(0)} [TEXT] $cleanText"
    }

    fun isModelAvailable(context: Context): Boolean = resolveModelFile(context) != null || hasBundledAsset(context)

    fun modelSizeMb(context: Context): Long {
        val f = resolveModelFile(context) ?: return 0L
        return (f.length() / (1024L * 1024L)).coerceAtLeast(1L)
    }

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

    private fun stageAssetModelIfPresent(context: Context): File? {
        if (!hasBundledAsset(context)) return null
        val dest = modelFile(context)
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "$MODEL_FILENAME.asset.part")
        return try {
            context.assets.open(MODEL_FILENAME).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, bufferSize = 65_536) }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest
        } catch (e: Exception) {
            tmp.delete()
            Log.w(TAG, "Failed staging bundled ONNX asset: ${e.message}")
            null
        }
    }

    private fun ensureLoadedWriteLocked(context: Context): Boolean {
        val tok = tokenizer ?: RobertaTokenizer.fromAssets(context.assets).also { tokenizer = it }
        val target = resolveModelFile(context) ?: stageAssetModelIfPresent(context) ?: return false
        if (ortSession != null && loadedPath == target.absolutePath) return true

        val prev = ortSession
        ortSession = null
        loadedPath = null
        try { prev?.close() } catch (_: Exception) {}

        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        val session = OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(2)
            opts.setInterOpNumThreads(1)
            env.createSession(target.absolutePath, opts)
        }
        ortSession = session
        loadedPath = target.absolutePath
        tokenizer = tok
        return true
    }

    suspend fun predictBurnout(context: Context, prompt: String): BurnoutPrediction? = withContext(Dispatchers.IO) {
        try {
            // Fast check/load under write lock only when session is absent or stale.
            val needLoad = rwLock.read { ortSession == null || tokenizer == null || loadedPath == null }
            if (needLoad) {
                val loaded = rwLock.write { ensureLoadedWriteLocked(context) }
                if (!loaded) return@withContext null
            }

            rwLock.read {
                val session = ortSession ?: return@read null
                val tok = tokenizer ?: return@read null
                val env = ortEnv ?: return@read null
                val enc = tok.encode(prompt)
                val shape = longArrayOf(1L, tok.maxLength.toLong())
                OnnxTensor.createTensor(env, LongBuffer.wrap(enc.inputIds), shape).use { ids ->
                    OnnxTensor.createTensor(env, LongBuffer.wrap(enc.attentionMask), shape).use { mask ->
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
            }
        } catch (e: Exception) {
            Log.w(TAG, "RoBERTa-LoRA ONNX inference failed: ${e.message}")
            null
        }
    }

    internal fun verifyValidSha256(metaJson: JSONObject, verifySignature: (JSONObject) -> Boolean): String? {
        if (!verifySignature(metaJson)) return null
        if (!metaJson.optBoolean("available", false)) return null
        val sha = metaJson.optString("sha256", "").trim()
        return if (HEX_64.matches(sha)) sha.lowercase() else null
    }

    suspend fun syncFromHubIfNeeded(context: Context, baseHttpUrl: String): Boolean = withContext(Dispatchers.IO) {
        if (!syncInFlight.compareAndSet(false, true)) return@withContext false
        val dest = modelFile(context)
        val tmp = File(dest.parentFile, "$MODEL_FILENAME.part")
        try {
            val (metaTs, metaNonce, metaSig) = CryptoUtils.signAuthHeadersWithNonce(context)
            val metaReq = Request.Builder()
                .url("$baseHttpUrl/api/models/roberta-burnout-lora.meta")
                .header("ngrok-skip-browser-warning", "true")
                .header("X-Friday-Timestamp", metaTs)
                .header("X-Friday-Nonce", metaNonce)
                .header("X-Friday-Signature", metaSig)
                .get()
                .build()

            val expectedSha: String = downloadClient.newCall(metaReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val obj = JSONObject(resp.body?.string() ?: "{}")
                verifyValidSha256(obj) { CryptoUtils.verifyHubMessage(it, context) }
                    ?: return@withContext false
            }

            val savedSha = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_SHA, null)
            if (dest.isFile && dest.length() > 1_000_000L && expectedSha.equals(savedSha, ignoreCase = true)) {
                return@withContext true
            }

            dest.parentFile?.mkdirs()
            val (dlTs, dlNonce, dlSig) = CryptoUtils.signAuthHeadersWithNonce(context)
            val dlReq = Request.Builder()
                .url("$baseHttpUrl/api/models/roberta-burnout-lora.onnx")
                .header("ngrok-skip-browser-warning", "true")
                .header("X-Friday-Timestamp", dlTs)
                .header("X-Friday-Nonce", dlNonce)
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
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                Log.w(TAG, "SHA-256 mismatch on downloaded RoBERTa-LoRA ONNX model")
                return@withContext false
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(PREF_SHA, actualSha).apply()
            rwLock.write {
                val prev = ortSession
                ortSession = null
                loadedPath = null
                try { prev?.close() } catch (_: Exception) {}
            }
            Log.i(TAG, "Synced RoBERTa-Burnout-LoRA INT8 ONNX (${dest.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "RoBERTa-LoRA hub sync skipped: ${e.message}")
            false
        } finally {
            if (tmp.exists()) tmp.delete()
            syncInFlight.set(false)
        }
    }

    fun deleteLocalModel(context: Context): Boolean {
        rwLock.write {
            val prev = ortSession
            ortSession = null
            loadedPath = null
            try { prev?.close() } catch (_: Exception) {}
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PREF_SHA).apply()
        val f = modelFile(context)
        return if (f.exists()) f.delete() else false
    }

    fun release() {
        rwLock.write {
            val prev = ortSession
            ortSession = null
            loadedPath = null
            try { prev?.close() } catch (_: Exception) {}
            tokenizer?.clearCache()
        }
    }
}
