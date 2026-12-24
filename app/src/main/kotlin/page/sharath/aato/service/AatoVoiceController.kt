package page.sharath.aato.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Main-looper voice dictation controller using Android's on-device [SpeechRecognizer] when available
 * (falling back cleanly to the platform [SpeechRecognizer] service).
 */
class AatoVoiceController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onRms: (Float) -> Unit = {},
    private val onStateChanged: (Boolean) -> Unit = {},
    private val onError: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var lastPartial: String = ""
    private var suppressNextClientError: Boolean = false
    private var destroyed: Boolean = false

    @Volatile
    private var listening: Boolean = false

    val isListening: Boolean
        get() = listening

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun setListeningState(active: Boolean) {
        if (listening != active) {
            listening = active
            onStateChanged(active)
        }
    }

    private fun ensureRecognizerOnMain(): SpeechRecognizer? {
        if (destroyed) return null
        recognizer?.let { return it }
        val created = runCatching {
            when {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                SpeechRecognizer.isRecognitionAvailable(appContext) ->
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                else -> null
            }
        }.getOrNull() ?: return null

        created.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    suppressNextClientError = false
                    setListeningState(true)
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onRms(normalized)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    onRms(0f)
                }

                override fun onError(error: Int) {
                    onRms(0f)
                    setListeningState(false)
                    if (destroyed) return
                    if (suppressNextClientError && error == SpeechRecognizer.ERROR_CLIENT) {
                        suppressNextClientError = false
                        return
                    }
                    suppressNextClientError = false
                    if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        lastPartial.isNotBlank()
                    ) {
                        val fallback = lastPartial
                        lastPartial = ""
                        onFinal(fallback)
                        return
                    }
                    onError(mapErrorMessage(error))
                }

                override fun onResults(results: Bundle?) {
                    onRms(0f)
                    setListeningState(false)
                    if (destroyed) return
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                        .ifBlank { lastPartial.trim() }
                    lastPartial = ""
                    if (text.isNotEmpty()) {
                        onFinal(text)
                    } else {
                        onError("No speech heard")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (destroyed) return
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        lastPartial = text
                        onPartial(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            }
        )
        recognizer = created
        return created
    }

    fun start(): Boolean {
        if (destroyed) return false
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            runOnMain { onError("Mic permission needed") }
            return false
        }
        val available = SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ||
            SpeechRecognizer.isRecognitionAvailable(appContext)
        if (!available) {
            runOnMain { onError("Speech recognition unavailable") }
            return false
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        }

        var started = true
        runOnMain {
            val sr = ensureRecognizerOnMain()
            if (sr == null) {
                started = false
                onError("Speech recognition unavailable")
                return@runOnMain
            }
            lastPartial = ""
            suppressNextClientError = false
            setListeningState(true)
            runCatching {
                sr.startListening(intent)
            }.onFailure { t ->
                started = false
                setListeningState(false)
                onError(t.message ?: "Failed to start microphone")
            }
        }
        return started
    }

    fun stop() {
        runOnMain {
            suppressNextClientError = true
            onRms(0f)
            setListeningState(false)
            runCatching { recognizer?.stopListening() }
        }
    }

    fun destroy() {
        destroyed = true
        runOnMain {
            suppressNextClientError = true
            onRms(0f)
            setListeningState(false)
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    private fun mapErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Voice input stopped"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission needed"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice engine busy"
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech service unavailable"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Language not supported"
        else -> "Voice input failed ($error)"
    }
}
