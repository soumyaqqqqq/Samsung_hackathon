package com.friday.node.data.remote

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.friday.node.utils.CrisisDetector
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

enum class VoiceState {
    IDLE,
    RECORDING,
    TRANSCRIBING,
    RESPONDING,
    ERROR
}

class VoiceAssistantManager(private val context: Context) {
    private val TAG = "FRIDAY_VoiceAssistant"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var state = VoiceState.IDLE
        private set

    var lastTranscript = ""
        private set

    var lastResponse = ""
        private set

    var lastError = ""
        private set

    var onStateChanged: ((VoiceState) -> Unit)? = null
    var onResultReceived: ((transcript: String, response: String) -> Unit)? = null
    var onErrorOccurred: ((String) -> Unit)? = null

    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var webSocket: WebSocket? = null

    private val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    fun startRecording() {
        if (state == VoiceState.RECORDING || state == VoiceState.TRANSCRIBING) return

        lastError = ""
        lastTranscript = ""
        lastResponse = ""

        audioFile = File(context.cacheDir, "friday_voice_temp.aac")
        audioFile?.delete()

        try {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16000)
                setAudioChannels(1)
                setOutputFile(audioFile!!.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            updateState(VoiceState.RECORDING)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaRecorder: ${e.message}", e)
            handleFailure("Microphone initialization failed: ${e.localizedMessage}")
        }
    }

    fun stopRecordingAndTranscribe() {
        if (state != VoiceState.RECORDING) return

        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
            mediaRecorder = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop MediaRecorder: ${e.message}", e)
            mediaRecorder = null
        }

        val file = audioFile
        if (file == null || !file.exists() || file.length() == 0L) {
            file?.delete()
            handleFailure("Audio recording was empty.")
            return
        }

        updateState(VoiceState.TRANSCRIBING)
        connectAndStreamAudio(file)
    }

    fun sendTextQuery(queryText: String) {
        if (state == VoiceState.RECORDING || state == VoiceState.TRANSCRIBING) return

        lastError = ""
        lastTranscript = ""
        lastResponse = ""

        // Crisis check locally BEFORE any network call
        if (CrisisDetector.detectCrisis(queryText)) {
            CrisisDetector.showCrisisNotification(context)
            lastTranscript = queryText
            lastResponse = CrisisDetector.HELPLINE_MESSAGE
            updateState(VoiceState.RESPONDING)
            mainHandler.post { onResultReceived?.invoke(lastTranscript, lastResponse) }
            return
        }

        updateState(VoiceState.TRANSCRIBING)

        val voiceUrl = WebSocketManager.getInstance().getVoiceWebSocketUrl()
        if (voiceUrl == null) {
            handleFailure("Not connected to FRIDAY Hub. Check network.")
            return
        }

        val (authTs, authNonce, authSig) = com.friday.node.utils.CryptoUtils.signAuthHeadersWithNonce(context)
        val request = Request.Builder()
            .url(voiceUrl)
            .header("X-Friday-Timestamp", authTs)
            .header("X-Friday-Nonce", authNonce)
            .header("X-Friday-Signature", authSig)
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val startMsg = JSONObject().apply {
                    put("type", "voice_start")
                    put("format", "text")
                }
                webSocket.send(startMsg.toString())

                val endMsg = JSONObject().apply {
                    put("type", "voice_end")
                    put("text", queryText)
                }
                webSocket.send(endMsg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                var shouldClose = false
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type", "")
                    if (type == "VOICE_TRANSCRIPTION") {
                        shouldClose = true
                        val error = json.optString("error", "")
                        if (error.isNotEmpty()) {
                            handleFailure("Error: $error")
                        } else {
                            val transcript = json.optString("text", "")
                            val reply = json.optString("response", "")
                            lastTranscript = transcript
                            lastResponse = reply
                            if (CrisisDetector.detectCrisis(transcript)) {
                                CrisisDetector.showCrisisNotification(context)
                                lastResponse = CrisisDetector.HELPLINE_MESSAGE
                            }
                            updateState(VoiceState.RESPONDING)
                            mainHandler.post { onResultReceived?.invoke(lastTranscript, lastResponse) }
                        }
                    } else if (type == "VOICE_ERROR") {
                        shouldClose = true
                        handleFailure("Hub error: ${json.optString("error", "")}")
                    }
                } catch (_: Exception) {
                    shouldClose = true
                    handleFailure("Invalid backend format.")
                } finally {
                    if (shouldClose) {
                        webSocket.close(1000, "Normal closure")
                        this@VoiceAssistantManager.webSocket = null
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@VoiceAssistantManager.webSocket !== webSocket || state == VoiceState.IDLE) return
                this@VoiceAssistantManager.webSocket = null
                handleFailure("Failed to connect to Voice Engine: ${t.message}")
            }
        })
    }

    private fun connectAndStreamAudio(file: File) {
        val voiceUrl = WebSocketManager.getInstance().getVoiceWebSocketUrl()
        if (voiceUrl == null) {
            file.delete()
            handleFailure("Not connected to FRIDAY Hub. Check network.")
            return
        }

        val (authTs, authNonce, authSig) = com.friday.node.utils.CryptoUtils.signAuthHeadersWithNonce(context)
        val request = Request.Builder()
            .url(voiceUrl)
            .header("X-Friday-Timestamp", authTs)
            .header("X-Friday-Nonce", authNonce)
            .header("X-Friday-Signature", authSig)
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val startMsg = JSONObject().apply {
                    put("type", "voice_start")
                    put("format", "aac")
                }
                webSocket.send(startMsg.toString())

                try {
                    val bytes = file.readBytes()
                    webSocket.send(bytes.toByteString())
                } catch (e: Exception) {
                    webSocket.close(1011, "Failed to read audio file")
                    handleFailure("Failed to send audio data.")
                    return
                } finally {
                    file.delete()
                }

                val endMsg = JSONObject().apply {
                    put("type", "voice_end")
                }
                webSocket.send(endMsg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                var shouldClose = false
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type", "")
                    if (type == "VOICE_TRANSCRIPTION") {
                        shouldClose = true
                        val error = json.optString("error", "")
                        if (error.isNotEmpty()) {
                            handleFailure("Transcription error: $error")
                        } else {
                            val transcript = json.optString("text", "")
                            val reply = json.optString("response", "")
                            lastTranscript = transcript
                            lastResponse = reply
                            if (CrisisDetector.detectCrisis(transcript)) {
                                CrisisDetector.showCrisisNotification(context)
                                lastResponse = CrisisDetector.HELPLINE_MESSAGE
                            }
                            updateState(VoiceState.RESPONDING)
                            mainHandler.post { onResultReceived?.invoke(lastTranscript, lastResponse) }
                        }
                    } else if (type == "VOICE_ERROR") {
                        shouldClose = true
                        handleFailure("Hub error: ${json.optString("error", "")}")
                    }
                } catch (_: Exception) {
                    shouldClose = true
                    handleFailure("Invalid backend format.")
                } finally {
                    if (shouldClose) {
                        webSocket.close(1000, "Normal closure")
                        this@VoiceAssistantManager.webSocket = null
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                file.delete()
                if (this@VoiceAssistantManager.webSocket !== webSocket || state == VoiceState.IDLE) return
                this@VoiceAssistantManager.webSocket = null
                handleFailure("Failed to connect to Voice Engine: ${t.message}")
            }
        })
    }

    fun cancel() {
        val activeWs = webSocket
        webSocket = null
        updateState(VoiceState.IDLE)

        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
        } catch (_: Exception) {}
        mediaRecorder = null
        audioFile?.delete()
        audioFile = null

        activeWs?.close(1000, "Canceled by user")
    }

    private fun updateState(newState: VoiceState) {
        state = newState
        mainHandler.post { onStateChanged?.invoke(newState) }
    }

    private fun handleFailure(msg: String) {
        lastError = msg
        state = VoiceState.ERROR
        mainHandler.post {
            onStateChanged?.invoke(VoiceState.ERROR)
            onErrorOccurred?.invoke(msg)
        }
    }
}
