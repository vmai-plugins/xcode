package digital.vmstudio.code.core.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Wake-word phrase used to trigger hands-free voice interaction. */
internal const val WAKE_WORD = "hey vm studio"

/**
 * Handles Bluetooth audio routing (SCO and modern CommunicationDevice API on Android 12+),
 * Text-to-Speech (TTS) output with lifecycle management, and SpeechRecognizer input.
 */
@Singleton
class VoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val voiceWakeLockManager: VoiceWakeLockManager,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var isTtsInitialized = false

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()
private val _wakeWordDetected = MutableStateFlow(false)
val wakeWordDetected: StateFlow<Boolean> = _wakeWordDetected.asStateFlow()

    private val _lastRecognizedText = MutableStateFlow<String?>(null)
    val lastRecognizedText: StateFlow<String?> = _lastRecognizedText.asStateFlow()

    init {
        initializeTts()
    }

    private fun initializeTts() {
        try {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val locale = Locale.getDefault()
                    val result = tts?.setLanguage(locale)
                    if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.setLanguage(Locale.US)
                    }
                    isTtsInitialized = true
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _isSpeaking.value = true
                        }

                        override fun onDone(utteranceId: String?) {
                            _isSpeaking.value = false
                        }

                        @Deprecated("Deprecated in Java", ReplaceWith("onError(utteranceId, -1)"))
                        @Suppress("DEPRECATION")
                        override fun onError(utteranceId: String?) {
                            _isSpeaking.value = false
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            _isSpeaking.value = false
                        }
                    })
                } else {
                    VmLog.w(LogCategory.VOICE, TAG, "TextToSpeech init failed with status: $status")
                }
            }
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Exception initializing TextToSpeech", e)
        }
    }

    /**
     * Routes audio through connected Bluetooth device (SCO / BLE / A2DP) safely across Android versions.
     */
    fun startBluetoothAudio() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED

                if (!hasPermission) {
                    VmLog.w(LogCategory.VOICE, TAG, "BLUETOOTH_CONNECT permission not granted")
                    return
                }

                val commDevices = audioManager.availableCommunicationDevices
                val btDevice = commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.setCommunicationDevice(btDevice)
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to start Bluetooth audio routing", e)
        }
    }

    /**
     * Restores normal audio routing and releases communication device lock.
     */
    fun stopBluetoothAudio() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to stop Bluetooth audio routing", e)
        }
    }

    fun speak(text: String) {
        if (!isTtsInitialized || text.isBlank()) return
        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    /**
     * Speaks text wrapped in SSML prosody for more natural, human-like pacing.
     * Uses a slightly slower rate and subtle pitch lift. Falls back to plain
     * [speak] if SSML is not supported by the active TTS engine.
     */
    fun speakNaturally(
        text: String,
        rate: Float = 0.92f,
        pitch: Float = 1.05f,
    ) {
        if (!isTtsInitialized || text.isBlank()) return
        val utteranceId = UUID.randomUUID().toString()
        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val ssml = "<speak><prosody rate=\"$rate\" pitch=\"$pitch\">$escaped</prosody></speak>"
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val result = tts?.speak(ssml, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        // -1 == ERROR, SSML not supported — fall back to plain text
        if (result == TextToSpeech.ERROR) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
    }

    /**
     * Returns the list of available TTS voices for the current locale,
     * sorted with the most natural-sounding (non-network, non-legacy) first.
     * Empty list if TTS is not initialized or no voices are available.
     */
    fun availableVoices(): List<VoiceInfo> {
        val engine = tts ?: return emptyList()
        val locale = Locale.getDefault()
        val voices = try {
            engine.voices?.filter { voice ->
                voice.locale.language == locale.language
            } ?: emptyList()
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to list voices", e)
            emptyList()
        }
        return voices.map { voice ->
            VoiceInfo(
                name = voice.name,
                locale = voice.locale.toString(),
                isNetwork = voice.isNetworkConnectionRequired,
                quality = voice.quality,
            )
        }.sortedWith(
            compareBy<VoiceInfo>({ it.isNetwork }, { -it.quality }, { it.name })
        )
    }

    /**
     * Sets the active TTS voice by name. Returns true if the voice was applied.
     */
    fun setVoice(voiceName: String): Boolean {
        val engine = tts ?: return false
        val voice = try {
            engine.voices?.firstOrNull { it.name == voiceName }
        } catch (e: Exception) {
            null
        }
        return if (voice != null) {
            engine.voice = voice
            true
        } else {
            false
        }
    }

    private var _speechRate: Float = 1.0f
    private var _pitch: Float = 1.0f

    /** Current TTS speech rate (1.0 = normal). */
    var speechRate: Float
        get() = _speechRate
        set(value) {
            _speechRate = value
            tts?.setSpeechRate(value)
        }

    /** Current TTS pitch (1.0 = normal). */
    var pitch: Float
        get() = _pitch
        set(value) {
            _pitch = value
            tts?.setPitch(value)
        }

    /** Data class describing an available TTS voice. */
    data class VoiceInfo(
        val name: String,
        val locale: String,
        val isNetwork: Boolean,
        val quality: Int,
    )

    fun stopSpeaking() {
        try {
            tts?.stop()
            _isSpeaking.value = false
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to stop TTS", e)
        }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Starts listening using Android SpeechRecognizer. Guaranteed to run on Main Looper.
     */
    fun startListening(
        onResult: (String) -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        runOnMainThread {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Speech recognition is not available on this device")
                return@runOnMainThread
            }

            val hasRecordPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasRecordPermission) {
                onError("RECORD_AUDIO permission is required for voice recognition")
                return@runOnMainThread
            }

            // Keep CPU & Wi-Fi alive so speech recognition survives screen lock / Doze.
            voiceWakeLockManager.acquire()

            try {
                stopListening()
                // Barge-in: stop any ongoing TTS when user begins speaking
                stopSpeaking()
                _wakeWordDetected.value = false

                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            _isListening.value = true
                        }

                        override fun onBeginningOfSpeech() {
                            // Interrupt TTS mid-utterance so the user can barge in
                            stopSpeaking()
                        }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}

                        override fun onEndOfSpeech() {
                            _isListening.value = false
                        }

                        override fun onError(error: Int) {
                            _isListening.value = false
                            val message = when (error) {
                                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                                SpeechRecognizer.ERROR_CLIENT -> "Client speech error"
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient permissions"
                                SpeechRecognizer.ERROR_NETWORK -> "Network error"
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
                                SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized"
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer is busy"
                                SpeechRecognizer.ERROR_SERVER -> "Server error"
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout"
                                else -> "Speech recognition error ($error)"
                            }
                            onError(message)
                        }

                        override fun onResults(results: Bundle?) {
                            _isListening.value = false
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val text = matches?.firstOrNull()
                            if (!text.isNullOrBlank()) {
                                _lastRecognizedText.value = text
                                onResult(text)
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val partial = matches?.firstOrNull()
                            partial?.let { _lastRecognizedText.value = it }
                            // Wake-word detection via partial results
                            val trimmed = partial?.lowercase()?.trim() ?: return
                            if (!trimmed.contains(WAKE_WORD)) return
                            _wakeWordDetected.value = true
                            stopListening()
                            onResult(trimmed.removePrefix(WAKE_WORD).trim())
                        }

                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                }
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                _isListening.value = false
                onError("Failed to start speech recognizer: ${e.message}")
            }
        }
    }

    /**
     * Passive wake-word mode: continuously listens for the [WAKE_WORD] phrase.
     * When the wake word is detected via partial results, [onWakeWordDetected]
     * fires and the recognizer automatically restarts in active mode so the user
     * can issue a command. If no wake word is heard the recognizer recycles so
     * monitoring survives Android's ~60s recognizer session limit.
     */
    fun startPassiveListening(
        onWakeWordDetected: () -> Unit,
        onError: (String) -> Unit = {},
    ) {
        _wakeWordDetected.value = false
        startListening(
            onResult = { text ->
                if (_wakeWordDetected.value) {
                    onWakeWordDetected()
                }
            },
            onError = onError,
        )
    }

    fun stopListening() {
        runOnMainThread {
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
                speechRecognizer = null
                _isListening.value = false
                // Release CPU/Wi-Fi lock when listening ends
                voiceWakeLockManager.release()
            } catch (e: Exception) {
                VmLog.w(LogCategory.VOICE, TAG, "Failed to stop speech recognizer", e)
            }
        }
    }

    fun shutdown() {
        stopBluetoothAudio()
        stopSpeaking()
        stopListening()
        try {
            tts?.shutdown()
            tts = null
            isTtsInitialized = false
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to shutdown TextToSpeech", e)
        }
    }

    companion object {
        private const val TAG = "VoiceManager"
    }
}
