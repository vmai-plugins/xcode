package digital.vmstudio.code.core.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.dispatcher.ApplicationScope
import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Wake-word phrase used to trigger hands-free voice interaction. */
internal const val WAKE_WORD = "hey vm studio"

/**
 * Handles Bluetooth audio routing (SCO and modern CommunicationDevice API on Android 12+),
 * Neural Cloud TTS (`/v1/audio/speech`) + HD on-device Text-to-Speech (TTS) with natural
 * sentence pacing, audio focus, and SpeechRecognizer input.
 */
@Singleton
class VoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val voiceWakeLockManager: VoiceWakeLockManager,
    private val preferencesRepository: dagger.Lazy<UserPreferencesRepository>,
    private val credentialStore: dagger.Lazy<SecureCredentialStore>,
    private val okHttpClient: dagger.Lazy<OkHttpClient>,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var tempAudioFile: File? = null
    private var speechJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var recognitionGeneration = 0
    private var isTtsInitialized = false
    @Volatile private var finalUtteranceId: String? = null
    @Volatile private var hasExplicitVoiceSelection = false
    private var audioFocusRequest: AudioFocusRequest? = null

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
                    tts?.let { engine ->
                        if (!hasExplicitVoiceSelection) {
                            selectBestHumanVoice(engine)
                        }
                        engine.setSpeechRate(_speechRate)
                        engine.setPitch(_pitch)
                    }
                    isTtsInitialized = true
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _isSpeaking.value = true
                        }

                        override fun onDone(utteranceId: String?) {
                            if (utteranceId == null || utteranceId == finalUtteranceId) {
                                _isSpeaking.value = false
                                abandonSpeechAudioFocus()
                            }
                        }

                        @Deprecated("Deprecated in Java", ReplaceWith("onError(utteranceId, -1)"))
                        @Suppress("DEPRECATION")
                        override fun onError(utteranceId: String?) {
                            _isSpeaking.value = false
                            abandonSpeechAudioFocus()
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            _isSpeaking.value = false
                            abandonSpeechAudioFocus()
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
        stopSpeaking()
        requestSpeechAudioFocus()
        val utteranceId = UUID.randomUUID().toString()
        finalUtteranceId = utteranceId
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    /**
     * Speaks text with human-like voice quality:
     * 1. Attempts OmniRoute / OpenAI Neural TTS (`/v1/audio/speech`, voice `nova`) when configured.
     * 2. Falls back seamlessly to the highest-quality on-device Neural/HD voice with
     *    sentence-by-sentence pacing and natural breathing pauses.
     */
    fun speakNaturally(
        text: String,
        rate: Float = 0.96f,
        pitch: Float = 1.02f,
    ) {
        val cleaned = text.trim()
        if (cleaned.isBlank()) return
        stopSpeaking()
        _isSpeaking.value = true
        speechJob = applicationScope.launch {
            val playedCloudAudio = tryCloudNeuralTts(cleaned, rate)
            if (!playedCloudAudio) {
                runOnMainThread {
                    speakWithLocalNeuralPacing(cleaned, rate, pitch)
                }
            }
        }
    }

    private suspend fun tryCloudNeuralTts(text: String, rate: Float): Boolean = withContext(ioDispatcher) {
        try {
            val prefs = preferencesRepository.get().preferences.first()
            val baseUrl = prefs.aiBaseUrl.trim().removeSuffix("/")
            val credId = prefs.aiApiKeyCredentialId ?: return@withContext false
            if (baseUrl.isBlank()) return@withContext false

            val secret = when (val res = credentialStore.get().read(credId)) {
                is VmResult.Success -> res.value
                is VmResult.Failure -> return@withContext false
            }
            val apiKey = try {
                secret.useAsString { it.trim() }
            } finally {
                secret.wipe()
            }
            if (apiKey.isBlank()) return@withContext false

            val endpoint = if (baseUrl.endsWith("/v1")) "$baseUrl/audio/speech" else "$baseUrl/v1/audio/speech"
            val payload = JSONObject().apply {
                put("model", "tts-1")
                put("voice", "nova")
                put("input", text.take(1500))
                put("speed", rate.coerceIn(0.7f, 1.4f).toDouble())
                put("response_format", "mp3")
            }
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val ttsClient = okHttpClient.get().newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()

            ttsClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext false
                val bytes = response.body?.bytes() ?: return@withContext false
                if (bytes.size < 256) return@withContext false

                val cacheFile = File(context.cacheDir, "xcode_voice_${System.currentTimeMillis()}.mp3")
                FileOutputStream(cacheFile).use { it.write(bytes) }
                playMp3File(cacheFile)
                true
            }
        } catch (e: Exception) {
            VmLog.d(LogCategory.VOICE, TAG, "Cloud neural TTS unavailable, using local HD voice: ${e.message}")
            false
        }
    }

    private fun playMp3File(file: File) {
        runOnMainThread {
            try {
                releaseMediaPlayer()
                tempAudioFile = file
                requestSpeechAudioFocus()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        _isSpeaking.value = false
                        releaseMediaPlayer()
                        abandonSpeechAudioFocus()
                    }
                    setOnErrorListener { _, _, _ ->
                        _isSpeaking.value = false
                        releaseMediaPlayer()
                        abandonSpeechAudioFocus()
                        true
                    }
                    prepare()
                    _isSpeaking.value = true
                    start()
                }
            } catch (e: Exception) {
                VmLog.w(LogCategory.VOICE, TAG, "MediaPlayer playback failed: ${e.message}")
                _isSpeaking.value = false
                releaseMediaPlayer()
                abandonSpeechAudioFocus()
            }
        }
    }

    private fun speakWithLocalNeuralPacing(text: String, rate: Float, pitch: Float) {
        val engine = tts
        if (!isTtsInitialized || engine == null) {
            _isSpeaking.value = false
            return
        }
        requestSpeechAudioFocus()
        engine.setSpeechRate(rate.coerceIn(0.65f, 1.5f))
        engine.setPitch(pitch.coerceIn(0.75f, 1.3f))

        val sentences = splitIntoSpeechSentences(text)
        if (sentences.isEmpty()) {
            _isSpeaking.value = false
            return
        }

        val lastId = UUID.randomUUID().toString()
        finalUtteranceId = lastId
        sentences.forEachIndexed { index, sentence ->
            val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val isLast = index == sentences.lastIndex
            val uid = if (isLast) lastId else "chunk_${index}_${UUID.randomUUID()}"
            engine.speak(sentence, mode, null, uid)
            if (!isLast) {
                engine.playSilentUtterance(175L, TextToSpeech.QUEUE_ADD, "pause_$index")
            }
        }
    }

    private fun splitIntoSpeechSentences(text: String): List<String> =
        text.split(Regex("(?<=[.!?\\n])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun selectBestHumanVoice(engine: TextToSpeech) {
        try {
            val locale = Locale.getDefault()
            val candidates = engine.voices?.filter { voice ->
                voice.locale.language == locale.language &&
                    !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }.orEmpty()
            val best = candidates.maxByOrNull { scoreHumanVoice(it, locale) }
            if (best != null) {
                engine.voice = best
                VmLog.d(LogCategory.VOICE, TAG, "Selected HD voice: ${best.name} (quality=${best.quality}, network=${best.isNetworkConnectionRequired})")
            }
        } catch (e: Exception) {
            VmLog.d(LogCategory.VOICE, TAG, "Could not auto-select HD voice: ${e.message}")
        }
    }

    private fun scoreHumanVoice(voice: Voice, targetLocale: Locale): Int {
        var score = voice.quality
        if (voice.locale.country == targetLocale.country) score += 150
        if (isNeuralVoiceName(voice.name)) score += 250
        if (voice.isNetworkConnectionRequired) score += 80
        return score
    }

    private fun isNeuralVoiceName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("neural") ||
            lower.contains("studio") ||
            lower.contains("wavenet") ||
            lower.contains("x-iom") ||
            lower.contains("x-sfg") ||
            lower.contains("x-tpf") ||
            lower.contains("x-iob") ||
            lower.contains("x-sfb") ||
            lower.contains("network")
    }

    /**
     * Returns the list of available TTS voices for the current locale,
     * sorted with the most natural-sounding (highest quality & neural) first.
     * Empty list if TTS is not initialized or no voices are available.
     */
    fun availableVoices(): List<VoiceInfo> {
        val engine = tts ?: return emptyList()
        val locale = Locale.getDefault()
        val voices = try {
            engine.voices?.filter { voice ->
                voice.locale.language == locale.language &&
                    !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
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
            compareBy<VoiceInfo>({ -it.quality }, { !isNeuralVoiceName(it.name) }, { !it.isNetwork }, { it.name })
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
            hasExplicitVoiceSelection = true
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
        speechJob?.cancel()
        speechJob = null
        finalUtteranceId = null
        try {
            releaseMediaPlayer()
            tts?.stop()
            _isSpeaking.value = false
            abandonSpeechAudioFocus()
        } catch (e: Exception) {
            VmLog.w(LogCategory.VOICE, TAG, "Failed to stop TTS", e)
        }
    }

    private fun releaseMediaPlayer() {
        try {
            mediaPlayer?.apply {
                if (isPlaying) stop()
                release()
            }
        } catch (_: Exception) {
        } finally {
            mediaPlayer = null
            tempAudioFile?.delete()
            tempAudioFile = null
        }
    }

    private fun requestSpeechAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .build()
                    .also { audioFocusRequest = it }
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {
        }
    }

    private fun abandonSpeechAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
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

            try {
                // Tear down first. stopListening releases the previous session's
                // locks, so acquiring before this call immediately released them.
                stopListening()
                // Barge-in: stop any ongoing TTS when user begins speaking
                stopSpeaking()
                _wakeWordDetected.value = false
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                }
                _lastRecognizedText.value = null
                voiceWakeLockManager.acquire()
                val generation = ++recognitionGeneration
                startRecognizer(generation, intent, preferOnDevice = false, onResult, onError)
            } catch (e: Exception) {
                _isListening.value = false
                voiceWakeLockManager.release()
                onError("Failed to start speech recognizer: ${e.message}")
            }
        }
    }

    private fun startRecognizer(
        generation: Int,
        intent: Intent,
        preferOnDevice: Boolean,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (generation != recognitionGeneration) return
        try {
            val recognizer = if (
                preferOnDevice &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (generation == recognitionGeneration) _isListening.value = true
                }

                override fun onBeginningOfSpeech() {
                    if (generation == recognitionGeneration) stopSpeaking()
                }

                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (generation == recognitionGeneration) _isListening.value = false
                }

                override fun onError(error: Int) {
                    if (generation != recognitionGeneration) return
                    _isListening.value = false

                    val canFallbackOnDevice =
                        !preferOnDevice &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                                error == SpeechRecognizer.ERROR_NETWORK) &&
                            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
                    if (canFallbackOnDevice) {
                        VmLog.i(LogCategory.VOICE, TAG, "Speech service disconnected; retrying with on-device recognition")
                        destroySpeechRecognizer()
                        startRecognizer(generation, intent, preferOnDevice = true, onResult, onError)
                        return
                    }

                    finishRecognition(generation)
                    onError(speechErrorMessage(error))
                }

                override fun onResults(results: Bundle?) {
                    if (generation != recognitionGeneration) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    finishRecognition(generation)
                    if (!text.isNullOrBlank()) {
                        _lastRecognizedText.value = text
                        onResult(text)
                    } else {
                        onError("No speech was recognized. Try again in a quieter place.")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (generation != recognitionGeneration) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?: return
                    _lastRecognizedText.value = partial
                    val trimmed = partial.lowercase().trim()
                    val wakeIndex = trimmed.indexOf(WAKE_WORD)
                    if (wakeIndex < 0) return
                    val command = trimmed.substring(wakeIndex + WAKE_WORD.length).trim()
                    _wakeWordDetected.value = true
                    finishRecognition(generation)
                    onResult(command)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            recognizer.startListening(intent)
            _isListening.value = true
        } catch (error: Exception) {
            if (generation == recognitionGeneration) {
                finishRecognition(generation)
                onError("Speech service could not start. Check that a voice recognition service is installed and try again.")
                VmLog.w(LogCategory.VOICE, TAG, "Failed to start speech recognizer", error)
            }
        }
    }

    private fun finishRecognition(generation: Int) {
        if (generation != recognitionGeneration) return
        recognitionGeneration++
        _isListening.value = false
        destroySpeechRecognizer()
        voiceWakeLockManager.release()
    }

    private fun destroySpeechRecognizer() {
        val current = speechRecognizer
        speechRecognizer = null
        runCatching { current?.cancel() }
        runCatching { current?.destroy() }
    }

    private fun speechErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio failed. Check that another app is not using the microphone."
        SpeechRecognizer.ERROR_CLIENT -> "Voice input was interrupted. Tap the microphone to try again."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice input."
        SpeechRecognizer.ERROR_NETWORK -> "Voice service is unavailable. Check your connection and try again."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice recognition timed out. Check your connection and try again."
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech was recognized. Try again in a quieter place."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice recognition is busy. Wait a moment and try again."
        SpeechRecognizer.ERROR_SERVER -> "The speech service failed. Try again in a moment."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn’t hear anything. Tap the microphone and speak when it is ready."
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
            "The speech service disconnected. The on-device retry was unavailable; check your speech-services app and try again."
        } else {
            "Speech recognition failed (code $error). Check your speech-services app and try again."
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
                recognitionGeneration++
                destroySpeechRecognizer()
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
