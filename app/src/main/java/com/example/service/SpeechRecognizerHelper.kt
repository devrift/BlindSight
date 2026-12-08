package com.example.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat

class SpeechRecognizerHelper(
    private val context: Context,
    private val onResult: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onListeningStateChanged: ((Boolean) -> Unit)? = null
) {
    private val tag = "SpeechRecognizerHelper"
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var recognitionSessionActive = false
    private var stopInProgress = false
    private var awaitingFinalResult = false
    @Volatile private var isPaused = false
    private var currentLanguageCode = "en-US"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var sessionGeneration = 0
    private val pauseCallbacks = mutableListOf<() -> Unit>()
    private var pauseTimeoutRunnable: Runnable? = null

    init {
        initRecognizer()
    }

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun initRecognizer() {
        mainHandler.post {
            destroyRecognizerInternal()

            if (!hasAudioPermission()) {
                Log.d(tag, "Audio permission not yet granted; recognizer initialization deferred.")
                return@post
            }

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                Log.w(tag, "Speech recognition service is not available on this device.")
                return@post
            }

            try {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(createListener(sessionGeneration))
                }
                Log.d(tag, "In-app SpeechRecognizer created successfully.")
            } catch (e: Exception) {
                Log.e(tag, "Failed to create SpeechRecognizer: ${e.message}", e)
                speechRecognizer = null
            }
        }
    }

    private fun destroyRecognizerInternal() {
        try {
            audioManager?.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        sessionGeneration++
        speechRecognizer = null
        isListening = false
        recognitionSessionActive = false
        stopInProgress = false
        awaitingFinalResult = false
    }

    private fun clearPauseTimeout() {
        pauseTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pauseTimeoutRunnable = null
    }

    /**
     * Runs callbacks only after the recognition session has ended (or a hard
     * timeout has destroyed it). Opening AudioRecord while the recognizer still
     * owns the microphone produces exactly the oscillation users hear.
     */
    private fun completePendingPauses() {
        if (pauseCallbacks.isEmpty()) {
            clearPauseTimeout()
            return
        }
        clearPauseTimeout()
        val callbacks = pauseCallbacks.toList()
        pauseCallbacks.clear()
        mainHandler.postDelayed({
            for (callback in callbacks) {
                try {
                    callback()
                } catch (e: Exception) {
                    Log.w(tag, "Pause callback failed: ${e.message}")
                }
            }
        }, 75L)
    }

    private fun armPauseTimeout() {
        if (pauseCallbacks.isEmpty()) return
        clearPauseTimeout()
        val timeout = Runnable {
            pauseTimeoutRunnable = null
            Log.w(tag, "Recognizer did not finish stopping in time; releasing it.")
            destroyRecognizerInternal()
            completePendingPauses()
        }
        pauseTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 1200L)
    }

    /**
     * Pick the most useful transcription from Android's candidates.
     *
     * Recognition only runs after the user taps, so there is no wake-word
     * matching here. A phrase such as "describe the scene" is simply a normal
     * command; ambient speech is never listened to in the first place.
     */
    private fun selectBestTranscript(candidates: List<String>): String {
        if (candidates.isEmpty()) return ""

        val normalized = candidates.map { normalizePhonetics(it) }
        val priorityKeywords = listOf(
            "describe the scene", "describe scene", "describe what is in front of me", "describe",
            "what is in front of me", "what's in front of me", "look ahead", "look around",
            "what time is it", "tell me the time", "battery level", "battery",
            "turn on flashlight", "turn off flashlight", "flashlight", "torch",
            "tell me a joke", "tell a joke", "who are you", "what is your name",
            "stop", "be quiet", "cancel",
            "नमस्ते", "ब्लाइंडसाइट", "सामने क्या है", "समय क्या है", "बैटरी कितनी है"
        )

        for (cand in normalized) {
            val low = cand.lowercase().trim()
            for (kw in priorityKeywords) {
                if (low.startsWith(kw) || low.contains(kw)) {
                    Log.d(tag, "Matched priority voice intent: \"$cand\" via keyword: \"$kw\"")
                    return cand
                }
            }
        }

        return normalized.first().trim()
    }

    private fun normalizePhonetics(raw: String): String {
        var text = raw.trim()
        val low = text.lowercase()

        if (low.startsWith("this tribe") || low.startsWith("the scribe") || low.startsWith("dis tribe") || low.startsWith("the stripe")) {
            text = text.replace(Regex("(?i)^this\\s+tribe|^the\\s+scribe|^dis\\s+tribe|^the\\s+stripe"), "describe")
        }
        if (low.contains("ब्लाइंड साइट") || low.contains("ब्लाइंड साइड") || low.contains("असिस्टेंट")) {
            text = text.replace(Regex("ब्लाइंड\\s+साइट|ब्लाइंड\\s+साइड|असिस्टेंट"), "ब्लाइंडसाइट")
        }

        return text
    }

    private fun buildIntent(languageCode: String): Intent {
        val lockedLocale = sanitizeLocale(languageCode)
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lockedLocale)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lockedLocale)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, lockedLocale)
            putExtra(RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES, arrayListOf(lockedLocale))
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
    }

    private fun createListener(generation: Int): RecognitionListener {
        fun isCurrentSession(): Boolean = generation == sessionGeneration
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!isCurrentSession()) return
                if (isPaused) {
                    try { speechRecognizer?.cancel() } catch (_: Exception) {}
                    return
                }
                isListening = true
                onListeningStateChanged?.invoke(true)
                Log.d(tag, "In-app recognizer ready for speech.")
            }

            override fun onBeginningOfSpeech() {
                if (!isCurrentSession()) return
                Log.d(tag, "Speech detected.")
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (!isCurrentSession()) return
            }

            override fun onBufferReceived(buffer: ByteArray?) {
                if (!isCurrentSession()) return
            }

            override fun onEndOfSpeech() {
                if (!isCurrentSession()) return
                isListening = false
                recognitionSessionActive = false
                stopInProgress = false
                awaitingFinalResult = true
                onListeningStateChanged?.invoke(false)
                // The recognizer may still be finalizing this utterance. Its
                // result/error callback (or the handoff timeout) releases the
                // microphone; opening AudioRecord here would still overlap it.
                Log.d(tag, "Speech ended. Processing audio.")
            }

            override fun onError(error: Int) {
                if (!isCurrentSession()) return
                isListening = false
                recognitionSessionActive = false
                stopInProgress = false
                awaitingFinalResult = false
                onListeningStateChanged?.invoke(false)
                completePendingPauses()

                Log.w(tag, "SpeechRecognizer onError: code=$error")

                // Results produced while speech was being cancelled for TTS or
                // direct recording must not leak into the new audio session.
                if (isPaused) return

                // Tap-only mode: never re-arm the recognizer here. Doing that
                // is what made the microphone oscillate after a no-match and
                // is what made an idle app listen without being asked.
                if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                ) {
                    onError("I didn't hear anything. Tap to speak again.")
                    return
                }

                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    onError("Microphone permission required. Please allow access in Settings.")
                    return
                }

                if (error == SpeechRecognizer.ERROR_AUDIO) {
                    onError("Microphone error. Tap again to retry.")
                    return
                }

                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                ) {
                    handleClientError()
                    return
                }

                onError("Speech recognition is unavailable right now. Tap to try again.")
            }

            override fun onResults(results: Bundle?) {
                if (!isCurrentSession()) return
                isListening = false
                recognitionSessionActive = false
                stopInProgress = false
                awaitingFinalResult = false
                onListeningStateChanged?.invoke(false)
                completePendingPauses()

                if (isPaused) return

                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                val bestText = selectBestTranscript(matches)
                Log.d(tag, "Recognized candidates: $matches -> Selected: \"$bestText\"")

                if (bestText.isNotBlank()) {
                    onResult(bestText)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isCurrentSession()) return
                // Keep recognizing the full user sentence without premature cut-off.
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                if (matches.isNotEmpty()) {
                    val cand = matches[0]
                    Log.v(tag, "Partial speech: \"$cand\"")
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {
                if (!isCurrentSession()) return
            }
        }
    }

    private fun handleClientError() {
        Log.w(tag, "Speech recognizer client failed; waiting for the next tap.")
        destroyRecognizerInternal()
        completePendingPauses()

        if (!isPaused) {
            onError("Speech recognition is unavailable right now. Tap to try again.")
        }
    }

    fun sanitizeLocale(raw: String): String {
        val low = raw.lowercase()
        return when {
            low.startsWith("hi") || low.startsWith("ur") -> "hi-IN"
            low.startsWith("pa") -> "pa-IN"
            low.startsWith("bn") -> "bn-IN"
            low.startsWith("en") && low.contains("us") -> "en-US"
            else -> "en-IN"
        }
    }

    fun startListening(languageCode: String = currentLanguageCode, forceRestart: Boolean = false) {
        mainHandler.post {
            val lockedLocale = sanitizeLocale(languageCode)
            currentLanguageCode = lockedLocale
            isPaused = false

            if (!hasAudioPermission()) {
                Log.d(tag, "Cannot start listening: RECORD_AUDIO permission missing.")
                return@post
            }

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Tap center button to speak.")
                return@post
            }

            if (speechRecognizer == null) {
                try {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                        setRecognitionListener(createListener(sessionGeneration))
                    }
                } catch (e: Exception) {
                    Log.e(tag, "createSpeechRecognizer failed in startListening: ${e.message}", e)
                    onError("Speech recognition is unavailable on this device.")
                    return@post
                }
            }

            if (isListening && !forceRestart) {
                Log.d(tag, "Already listening, keeping active session.")
                return@post
            }

            try {
                speechRecognizer?.cancel()
            } catch (e: Exception) {
                Log.w(tag, "Cancel error: ${e.message}")
            }

            // Invalidate callbacks from the cancelled session before starting
            // the next one. Without this, an old ERROR_CLIENT/onResults can land
            // after the new start and reset its state, causing a restart loop.
            sessionGeneration++
            val generation = sessionGeneration
            try {
                speechRecognizer?.setRecognitionListener(createListener(generation))
            } catch (e: Exception) {
                Log.w(tag, "Could not refresh recognition listener: ${e.message}")
            }

            val intent = buildIntent(lockedLocale)

            try {
                audioManager?.mode = AudioManager.MODE_NORMAL
                speechRecognizer?.startListening(intent)
                isListening = true
                recognitionSessionActive = true
                stopInProgress = false
                awaitingFinalResult = false
                Log.d(tag, "In-app startListening called successfully with clean audio stream.")
            } catch (e: Exception) {
                try { audioManager?.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
                Log.e(tag, "Error invoking startListening: ${e.message}", e)
                handleClientError()
            }
        }
    }

    /**
     * Stop before the caller opens another audio input. The callback runs only
     * after the recognizer's result/error callback has ended the session (or a
     * timeout has destroyed it). Calling AudioRecord.startRecording() immediately
     * after this method is what made the two mic clients fight.
     */
    fun pauseListening(onPaused: (() -> Unit)? = null) {
        isPaused = true
        mainHandler.post {
            if (onPaused != null) {
                pauseCallbacks.add(onPaused)
            }
            val needsReleaseWait = isListening || recognitionSessionActive ||
                stopInProgress || awaitingFinalResult
            stopListeningInternal()
            if (!needsReleaseWait) {
                completePendingPauses()
            } else {
                armPauseTimeout()
            }
        }
    }

    /**
     * Finish the current utterance but keep the session's result path alive.
     * This is the tap-to-stop counterpart to startListening: onResults still
     * reaches the ViewModel, which then pauses the recognizer for thinking/TTS.
     */
    fun finishListening() {
        mainHandler.post {
            isPaused = false
            stopListeningInternal()
        }
    }

    fun stopListening() {
        mainHandler.post {
            isPaused = true
            stopListeningInternal()
        }
    }

    private fun stopListeningInternal() {
        val hasSession = isListening || recognitionSessionActive ||
            stopInProgress || awaitingFinalResult
        if (!hasSession) {
            onListeningStateChanged?.invoke(false)
            return
        }

        isListening = false
        stopInProgress = true
        onListeningStateChanged?.invoke(false)
        try {
            audioManager?.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
        try {
            speechRecognizer?.stopListening()
        } catch (e: Exception) {
            Log.w(tag, "Error stopping listening: ${e.message}")
            destroyRecognizerInternal()
            completePendingPauses()
        }
    }

    fun onPermissionGranted(languageCode: String = currentLanguageCode) {
        mainHandler.post {
            Log.d(tag, "Microphone permission confirmed. Standby ready.")
            clearPauseTimeout()
            pauseCallbacks.clear()
            destroyRecognizerInternal()
            initRecognizer()
        }
    }

    fun destroy() {
        mainHandler.post {
            isPaused = true
            clearPauseTimeout()
            pauseCallbacks.clear()
            mainHandler.removeCallbacksAndMessages(null)
            destroyRecognizerInternal()
        }
    }

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)
}
