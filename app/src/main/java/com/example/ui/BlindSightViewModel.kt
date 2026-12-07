package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.AppState
import com.example.data.model.CameraFrameData
import com.example.data.model.CameraSource
import com.example.data.model.ChatMessage
import com.example.data.model.ListenMode
import com.example.data.model.MemoryFact
import com.example.data.model.ReflexAlert
import com.example.data.model.ReflexTelemetry
import com.example.data.model.SupportedLanguage
import com.example.data.model.TactileAction
import com.example.data.repository.CompanionRepository
import com.example.data.model.NearbyDiscoveredDevice
import com.example.service.AppUpdateHelper
import com.example.service.DirectAudioRecorder
import com.example.service.HapticHelper
import com.example.service.SpeechRecognizerHelper
import com.example.service.TtsHelper
import com.example.service.UpdateDownloadState
import com.example.service.UpdateInfo
import com.example.service.VoicePersona
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class UiState(
    val appState: AppState = AppState.IDLE,
    val language: SupportedLanguage = SupportedLanguage.ENGLISH,
    val statusText: String = "BlindSight active. Tap lower glass to speak.",
    val heardText: String = "",
    val speechInput: String = "",
    val isAutoSweeping: Boolean = false,
    val isCameraScanning: Boolean = false,
    val textSizeMultiplier: Float = 1.0f,
    val isDarkMode: Boolean = true,
    val isStandbyPaused: Boolean = false,
    val highContrastYellow: Boolean = false,
    val gatewayUrl: String = "",
    // Whether a gateway token is stored. The token itself is deliberately NOT in
    // this state object: UiState is copied, logged and observed all over the app,
    // and a secret in a state flow is one debug print away from leaking.
    val gatewayTokenConfigured: Boolean = false,
    val latestFrameBytes: ByteArray? = null,
    val latestFrameSource: CameraSource = CameraSource.NONE,
    val isPhoneCameraFallbackEnabled: Boolean = true,
    val isHardwareGlassesConnected: Boolean = false,
    val voicePersona: VoicePersona = VoicePersona.AUTO,
    val singleTapAction: TactileAction = TactileAction.START_LISTENING,
    val doubleTapAction: TactileAction = TactileAction.DESCRIBE_SCENE,
    val tripleTapAction: TactileAction = TactileAction.READ_TEXT,
    val canInstallPackages: Boolean = true,
    val showSettingsDialog: Boolean = false,
    val showHistoryDialog: Boolean = false,
    val showTelemetryModal: Boolean = false,
    val bleLink: String = "off",
    val bleLastRule: String = "",
    val bleError: String = ""
)

class BlindSightViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = CompanionRepository(application)
    private val hapticHelper = HapticHelper(application)
    private val updateHelper = AppUpdateHelper(application)
    // BLE bridge to the glasses: reflex events + no-portal provisioning.
    private val glassesBle = com.example.service.GlassesBleClient(application, viewModelScope)
    private var ttsHelper: TtsHelper? = null
    private var speechRecognizerHelper: SpeechRecognizerHelper? = null
    private var directAudioRecorder: com.example.service.DirectAudioRecorder? = null

    /** True only while the DirectAudioRecorder + transcription path owns the mic. */
    private var isDirectCommandCapture = false
    private var directStartPending = false
    private var directCaptureGeneration = 0
    private var isCommandFinishPending = false
    private var systemCommandGeneration = 0

    val facts: StateFlow<List<MemoryFact>> = repository.facts
    val history: StateFlow<List<ChatMessage>> = repository.history
    val telemetry: StateFlow<ReflexTelemetry> = repository.telemetry
    val discoveredDevices: StateFlow<List<NearbyDiscoveredDevice>> = repository.discoveredDevices

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val updateState: StateFlow<UpdateDownloadState> = _updateState.asStateFlow()

    private var autoSweepJob: Job? = null

    private var isUserCommandActive = false

    // The same Bluetooth failure must not be announced twice in a row.
    private var lastSpokenBleError: String? = null

    init {
        val prefs = application.getSharedPreferences("blindsight_app_prefs", Context.MODE_PRIVATE)
        val sTap = TactileAction.entries.find { it.name == prefs.getString("tactile_single_tap", TactileAction.START_LISTENING.name) } ?: TactileAction.START_LISTENING
        val dTap = TactileAction.entries.find { it.name == prefs.getString("tactile_double_tap", TactileAction.DESCRIBE_SCENE.name) } ?: TactileAction.DESCRIBE_SCENE
        val tTap = TactileAction.entries.find { it.name == prefs.getString("tactile_triple_tap", TactileAction.READ_TEXT.name) } ?: TactileAction.READ_TEXT

        _uiState.value = _uiState.value.copy(
            isPhoneCameraFallbackEnabled = repository.isPhoneCameraFallbackEnabled(),
            singleTapAction = sTap,
            doubleTapAction = dTap,
            tripleTapAction = tTap,
            canInstallPackages = updateHelper.canInstallPackages(),
            gatewayUrl = repository.getGatewayUrl(),
            gatewayTokenConfigured = repository.getGatewayToken().isNotEmpty()
        )

        viewModelScope.launch {
            glassesBle.state.collect { st ->
                _uiState.value = _uiState.value.copy(bleLink = st.name)
            }
        }
        viewModelScope.launch {
            glassesBle.lastEvent.collect { ev ->
                if (ev != null) {
                    _uiState.value = _uiState.value.copy(bleLastRule = ev.rule)
                    speak(ev.rule)  // audio from the phone, through the user's earphones
                }
            }
        }
        // Fail loudly: a Bluetooth failure that only changes a label on screen is
        // invisible to a blind user, and the warnings then simply never arrive.
        viewModelScope.launch {
            glassesBle.lastError.collect { err ->
                val text = err.orEmpty()
                _uiState.value = _uiState.value.copy(bleError = text)
                if (text.isNotBlank() && text != lastSpokenBleError) {
                    lastSpokenBleError = text
                    speak(text)
                } else if (text.isBlank()) {
                    lastSpokenBleError = null
                }
            }
        }
        viewModelScope.launch {
            glassesBle.provisionState.collect { st ->
                if (st == com.example.service.GlassesBleClient.ProvisionState.Accepted) {
                    speak("Setup details sent to the glasses. They are restarting to join the network.")
                }
                // Rejected already carries its own spoken reason via lastError.
            }
        }

        viewModelScope.launch {
            repository.telemetry.collect { tel ->
                _uiState.value = _uiState.value.copy(
                    isHardwareGlassesConnected = tel.isHardwareConnected
                )
            }
        }

        // Active hardware connection monitor (probes glasses / edge gateway)
        viewModelScope.launch {
            while (isActive) {
                val connected = repository.checkHardwareConnection()
                _uiState.value = _uiState.value.copy(
                    isHardwareGlassesConnected = connected
                )
                delay(if (connected) 5000L else 3500L)
            }
        }

        checkForUpdates(silent = true)
        directAudioRecorder = com.example.service.DirectAudioRecorder(
            onSilenceDetected = {
                finishListeningAndProcess()
            }
        )

        ttsHelper = TtsHelper(application) { ready ->
            if (ready) {
                ttsHelper?.setGatewayUrl(repository.getGatewayUrl())
                speak("BlindSight assistant active. Say \"Hey BlindSight\" or tap the center button.")
            }
        }

        speechRecognizerHelper = SpeechRecognizerHelper(
            context = application,
            onResult = { text ->
                onSpeechResult(text)
            },
            onError = { err ->
                val directIsActive = isDirectCommandCapture && directAudioRecorder?.recording == true
                val systemCommandFailed = _uiState.value.appState == AppState.COMMAND_LISTENING &&
                    !isDirectCommandCapture && !directIsActive
                val permissionFailed = err.contains("permission", ignoreCase = true)
                if (isCommandFinishPending) {
                    isCommandFinishPending = false
                    isUserCommandActive = false
                    _uiState.value = _uiState.value.copy(
                        appState = AppState.IDLE,
                        statusText = err
                    )
                    resumeWakeWordAfterCommand()
                } else if (systemCommandFailed && !permissionFailed) {
                    // The platform recognizer can be present yet unusable
                    // (missing service, network-only recognizer offline, audio
                    // client error). Retry through the recorder/gateway path
                    // instead of leaving the user speaking into a dead mic.
                    startDirectCommandCapture()
                } else if (systemCommandFailed) {
                    _uiState.value = _uiState.value.copy(
                        appState = AppState.IDLE,
                        statusText = err
                    )
                }
                if (permissionFailed || err.contains("audio", ignoreCase = true) ||
                    err.contains("microphone", ignoreCase = true)
                ) {
                    ttsHelper?.playEarcon(TtsHelper.EarconType.ERROR)
                }
            },
            onListeningStateChanged = { listening ->
                // Do not kill COMMAND_LISTENING here; DirectAudioRecorder and VAD manage recording duration
            }
        ).apply {
            isContinuousMode = true
        }

        // Automatically start listening for "Hey BlindSight" wake word on app launch!
        if (hasMicrophonePermission()) {
            speechRecognizerHelper?.startListening(_uiState.value.language.code)
        }
    }

    fun hasMicrophonePermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun onMicrophonePermissionGranted() {
        // onPermissionGranted starts exactly once. Calling startListening here as
        // well reset the same recognizer twice in one frame.
        speechRecognizerHelper?.onPermissionGranted(_uiState.value.language.code)
    }

    fun getGeminiApiKey(): String = repository.getGeminiApiKey()

    /**
     * Save or clear the gateway's BLINDSIGHT_API_TOKEN.
     *
     * The token is written straight to the repository and only a configured-or-not
     * boolean is kept in UiState, so the secret is never held in a state flow.
     * This does not claim the token is correct: /api/health is public, so there is
     * no cheap way to verify it here. The next gateway request either succeeds or
     * falls back to the offline answers, which say they are offline.
     */
    fun setGatewayToken(token: String) {
        repository.setGatewayToken(token)
        val configured = repository.getGatewayToken().isNotEmpty()
        _uiState.value = _uiState.value.copy(gatewayTokenConfigured = configured)
        hapticHelper.vibrateConfirm()
        speak(
            if (configured) "Gateway access token saved. It will be sent with gateway requests."
            else "Gateway access token cleared. Gateway requests will be sent without one."
        )
    }

    fun setGeminiApiKey(key: String) {
        repository.setGeminiApiKey(key)
        hapticHelper.vibrateConfirm()
        val msg = if (key.isNotBlank()) "Gemini API key saved." else "Gemini API key cleared. Using local offline mode."
        speak(msg)
    }


    fun getGatewayUrl(): String = repository.getGatewayUrl()

    fun setGatewayUrl(url: String) {
        repository.setGatewayUrl(url)
        val cleanUrl = repository.getGatewayUrl()
        _uiState.value = _uiState.value.copy(gatewayUrl = cleanUrl)
        ttsHelper?.setGatewayUrl(cleanUrl)
        hapticHelper.vibrateConfirm()
        viewModelScope.launch {
            val connected = repository.checkHardwareConnection()
            val finalUrl = repository.getGatewayUrl()
            _uiState.value = _uiState.value.copy(
                isHardwareGlassesConnected = connected,
                gatewayUrl = finalUrl
            )
            if (connected) {
                hapticHelper.vibrateConfirm()
                speak("Smart glasses connected successfully at $finalUrl.")
            } else {
                speak("Smart glasses address saved. Scanning hotspot network for hardware.")
            }
        }
    }

    fun connectToDiscoveredDevice(device: NearbyDiscoveredDevice) {
        hapticHelper.vibrateConfirm()
        setGatewayUrl(device.targetUrl)
        val announcement = "Connecting to ${device.name}..."
        _uiState.value = _uiState.value.copy(statusText = announcement)
        speak(announcement)
        viewModelScope.launch {
            val connected = repository.checkHardwareConnection()
            if (connected) {
                _uiState.value = _uiState.value.copy(
                    isHardwareGlassesConnected = true,
                    gatewayUrl = repository.getGatewayUrl()
                )
                hapticHelper.vibrateConfirm()
                speak("Smart glasses connected successfully.")
            } else {
                val found = repository.autoDiscoverGlasses()
                if (found != null) {
                    _uiState.value = _uiState.value.copy(
                        isHardwareGlassesConnected = true,
                        gatewayUrl = found
                    )
                    hapticHelper.vibrateConfirm()
                    speak("Smart glasses found and connected at $found.")
                } else {
                    speak("Could not reach glasses. Please verify your glasses are powered on and connected to your hotspot.")
                }
            }
        }
    }

    fun autoScanGlasses() {
        hapticHelper.vibrateTap()
        speak("Scanning your network for smart glasses...")
        repository.clearDiscoveredDevices()
        viewModelScope.launch {
            val found = repository.autoDiscoverGlasses()
            if (found != null) {
                _uiState.value = _uiState.value.copy(
                    isHardwareGlassesConnected = true,
                    gatewayUrl = found
                )
                hapticHelper.vibrateConfirm()
                speak("Smart glasses found and connected at $found.")
            } else {
                val connected = repository.checkHardwareConnection()
                _uiState.value = _uiState.value.copy(
                    isHardwareGlassesConnected = connected,
                    gatewayUrl = repository.getGatewayUrl()
                )
                if (connected) {
                    speak("Smart glasses connected at ${repository.getGatewayUrl()}.")
                } else {
                    speak("Glasses not detected. Ensure your smart glasses are powered on or connected to blindsight-setup Wi-Fi.")
                }
            }
        }
    }

    fun setVoicePersona(persona: VoicePersona) {
        _uiState.value = _uiState.value.copy(voicePersona = persona)
        ttsHelper?.setVoicePersona(persona)
        hapticHelper.vibrateConfirm()
        speak("Voice set to ${persona.label}.")
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (!silent) {
            _updateState.value = UpdateDownloadState.Checking
        }
        updateHelper.checkForUpdate(
            onResult = { info ->
                if (info != null) {
                    _updateState.value = UpdateDownloadState.Available(info)
                    hapticHelper.vibrateConfirm()
                    if (!silent) {
                        speak("Update version ${info.versionName} is ready to install.")
                    }
                } else if (!silent) {
                    _updateState.value = UpdateDownloadState.Idle
                    speak("Your BlindSight app is already on the newest version.")
                }
            },
            onError = { err ->
                if (!silent) {
                    _updateState.value = UpdateDownloadState.Error(err)
                    speak("Could not reach update server.")
                }
            },
            // Not an onError: the server answered fine, it just has a build this
            // installed app can never install. Reporting a network fault here
            // would send someone looking for the wrong problem. Spoken only on an
            // explicit check - at startup this would be a lecture on every single
            // launch about something the user cannot fix.
            onIncompatible = { message ->
                Log.i("BlindSightViewModel", "Update not installable: $message")
                _updateState.value = UpdateDownloadState.Error(message)
                if (!silent) {
                    speak(
                        "A newer BlindSight exists, but it is signed with a different key, " +
                            "so Android will not install it over your current app. To move to " +
                            "it you would need to uninstall BlindSight first, and that deletes " +
                            "your saved memories and settings."
                    )
                }
            }
        )
    }

    fun startUpdateDownload(info: UpdateInfo) {
        _updateState.value = UpdateDownloadState.Downloading(0)
        hapticHelper.vibrateConfirm()
        speak("Downloading BlindSight update...")
        updateHelper.downloadAndInstall(
            info = info,
            onProgress = { percent ->
                _updateState.value = UpdateDownloadState.Downloading(percent)
            },
            onReady = { apkFile ->
                if (updateHelper.canInstallPackages()) {
                    _updateState.value = UpdateDownloadState.ReadyToInstall(apkFile)
                    updateHelper.triggerInstall(apkFile)
                } else {
                    _updateState.value = UpdateDownloadState.PermissionRequired(apkFile, info)
                    updateHelper.openInstallPermissionSettings()
                    speak("Opening Settings to allow BlindSight update installation.")
                }
            },
            onError = { err ->
                _updateState.value = UpdateDownloadState.Error(err)
                speak("Update download failed: $err")
            }
        )
    }

    fun openInstallPermissionSettings() {
        updateHelper.openInstallPermissionSettings()
    }

    fun installDownloadedUpdate(apkFile: java.io.File) {
        if (updateHelper.canInstallPackages()) {
            _updateState.value = UpdateDownloadState.ReadyToInstall(apkFile)
            updateHelper.triggerInstall(apkFile)
        } else {
            updateHelper.openInstallPermissionSettings()
        }
    }

    fun checkPendingUpdateInstall() {
        val current = _updateState.value
        if (current is UpdateDownloadState.PermissionRequired) {
            if (updateHelper.canInstallPackages()) {
                _updateState.value = UpdateDownloadState.ReadyToInstall(current.apkFile)
                updateHelper.triggerInstall(current.apkFile)
            }
        }
    }

    fun dismissUpdateDialog() {
        _updateState.value = UpdateDownloadState.Idle
    }

    fun setSingleTapAction(action: TactileAction) {
        _uiState.value = _uiState.value.copy(singleTapAction = action)
        getApplication<Application>().getSharedPreferences("blindsight_app_prefs", Context.MODE_PRIVATE)
            .edit().putString("tactile_single_tap", action.name).apply()
        hapticHelper.vibrateConfirm()
        speak("Single tap set to ${action.label}")
    }

    fun setDoubleTapAction(action: TactileAction) {
        _uiState.value = _uiState.value.copy(doubleTapAction = action)
        getApplication<Application>().getSharedPreferences("blindsight_app_prefs", Context.MODE_PRIVATE)
            .edit().putString("tactile_double_tap", action.name).apply()
        hapticHelper.vibrateConfirm()
        speak("Double tap set to ${action.label}")
    }

    fun setTripleTapAction(action: TactileAction) {
        _uiState.value = _uiState.value.copy(tripleTapAction = action)
        getApplication<Application>().getSharedPreferences("blindsight_app_prefs", Context.MODE_PRIVATE)
            .edit().putString("tactile_triple_tap", action.name).apply()
        hapticHelper.vibrateConfirm()
        speak("Triple tap set to ${action.label}")
    }

    fun refreshInstallPermissionStatus() {
        _uiState.value = _uiState.value.copy(canInstallPackages = updateHelper.canInstallPackages())
    }

    fun resumeWakeWordListening() {
        if (hasMicrophonePermission()) {
            if (_uiState.value.appState == AppState.IDLE || _uiState.value.appState == AppState.STANDBY_PAUSED) {
                speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
            }
        }
    }

    fun onTactileDoubleTap() {
        executeTactileAction(_uiState.value.doubleTapAction)
    }

    fun onTactileTripleTap() {
        executeTactileAction(_uiState.value.tripleTapAction)
    }

    fun executeTactileAction(action: TactileAction) {
        hapticHelper.vibrateConfirm()
        when (action) {
            TactileAction.START_LISTENING -> onTactileSingleTap()
            TactileAction.DESCRIBE_SCENE -> describeScene()
            TactileAction.READ_TEXT -> readVisibleText()
            TactileAction.SILENCE_SPEECH -> stopSpeaking()
            TactileAction.ANNOUNCE_STATUS -> {
                val timeStr = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date())
                val battery = repository.getBatteryStatus()
                speak("Current time is $timeStr. $battery.")
            }
        }
    }

    fun refreshLatestHardwareFrame() {
        viewModelScope.launch {
            val frameData = repository.captureFreshFrameWithSource()
            if (frameData.bytes != null && frameData.bytes.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(
                    latestFrameBytes = frameData.bytes,
                    latestFrameSource = frameData.source
                )
            }
        }
    }

    fun onTripleTapTriggered() {
        hapticHelper.vibrateAlert()
        onGiantMicClick()
    }

    fun onGiantMicClick() {
        hapticHelper.vibrateTap()
        val currentState = _uiState.value.appState
        if (currentState == AppState.SPEAKING) {
            stopSpeaking()
            return
        }

        if (currentState == AppState.COMMAND_LISTENING) {
            if (isDirectCommandCapture) {
                // User tapped again to finish the cloud-transcription capture.
                finishListeningAndProcess()
            } else {
                // Ask the recognizer to finalize what the user just said.
                // Keep COMMAND_LISTENING until onResults arrives so the words
                // are processed; pausing here would throw them away.
                beginCommandFinish()
            }
            return
        }

        if (!hasMicrophonePermission()) {
            _uiState.value = _uiState.value.copy(
                statusText = "Microphone permission required. Please allow access in Settings."
            )
            speak("Microphone permission required. Please allow access in Settings.")
            return
        }

        isUserCommandActive = true
        if (speechRecognizerHelper?.isAvailable() == true) {
            startSystemCommandCapture()
        } else {
            startDirectCommandCapture()
        }
    }

    /**
     * Preferred command path: Android's speech recognizer needs no provider key
     * and can answer even when the gateway is offline. The wake-word listener
     * already owns this recognizer, so this avoids a microphone handoff.
     */
    private fun startSystemCommandCapture() {
        isDirectCommandCapture = false
        isCommandFinishPending = false
        _uiState.value = _uiState.value.copy(
            appState = AppState.COMMAND_LISTENING,
            statusText = "Listening… Speak your question to BlindSight."
        )
        // The always-on wake-word recognizer is usually already listening.
        // Reuse that active session instead of cancelling/restarting it.
        speechRecognizerHelper?.startListening(_uiState.value.language.code, forceRestart = false)
        armSystemCommandTimeout()
    }

    /**
     * The platform recognizer can time out without ever producing an error the
     * UI sees (it simply reports no-match and continuous mode re-arms). Without
     * this deadline, a tap that captured no speech leaves COMMAND_LISTENING on
     * screen forever while the recognizer keeps cycling the microphone.
     */
    private fun armSystemCommandTimeout() {
        val generation = ++systemCommandGeneration
        viewModelScope.launch {
            delay(15000L)
            if (generation != systemCommandGeneration) return@launch
            if (_uiState.value.appState != AppState.COMMAND_LISTENING ||
                isDirectCommandCapture
            ) return@launch
            isUserCommandActive = false
            isCommandFinishPending = false
            _uiState.value = _uiState.value.copy(
                appState = AppState.IDLE,
                statusText = "I didn't hear anything. Tap to speak or say 'Hey BlindSight'."
            )
            resumeWakeWordAfterCommand()
        }
    }

    private fun cancelSystemCommandTimeout() {
        systemCommandGeneration++
    }

    /** Return to always-on wake-word listening after a command attempt. */
    private fun resumeWakeWordAfterCommand() {
        val language = _uiState.value.language.code
        val generation = systemCommandGeneration
        speechRecognizerHelper?.pauseListening {
            // A new tap may have started another command while the recognizer
            // was releasing. Only resume wake-word mode if nothing superseded us.
            if (generation == systemCommandGeneration &&
                _uiState.value.appState == AppState.IDLE
            ) {
                speechRecognizerHelper?.resumeListening(language)
            }
        }
    }

    /**
     * Fallback for devices without a system recognition service. The WAV goes
     * to the gateway's /api/transcribe (or a user-supplied direct key).
     */
    private fun startDirectCommandCapture() {
        cancelSystemCommandTimeout()
        isDirectCommandCapture = true
        isCommandFinishPending = false
        directStartPending = true
        val generation = ++directCaptureGeneration
        ttsHelper?.playEarcon(TtsHelper.EarconType.LISTEN)
        _uiState.value = _uiState.value.copy(
            appState = AppState.COMMAND_LISTENING,
            statusText = "Listening… Speak your question to BlindSight."
        )
        val helper = speechRecognizerHelper
        if (helper == null) {
            beginDirectRecording(generation)
        } else {
            helper.pauseListening { beginDirectRecording(generation) }
        }
    }

    private fun beginDirectRecording(generation: Int) {
        // A second tap may have cancelled this capture while the recognizer
        // was still releasing the microphone. Do not open AudioRecord for the
        // stale request.
        if (generation != directCaptureGeneration ||
            !isDirectCommandCapture ||
            _uiState.value.appState != AppState.COMMAND_LISTENING
        ) return
        directStartPending = false
        val started = directAudioRecorder?.startRecording() ?: false
        if (!started) {
            isDirectCommandCapture = false
            _uiState.value = _uiState.value.copy(
                appState = AppState.IDLE,
                statusText = "The microphone could not start. Tap to try again."
            )
            speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
        }
    }

    private fun beginCommandFinish() {
        cancelSystemCommandTimeout()
        isCommandFinishPending = true
        _uiState.value = _uiState.value.copy(
            statusText = "Processing your words…"
        )
        speechRecognizerHelper?.finishListening()
        viewModelScope.launch {
            delay(4000L)
            if (isCommandFinishPending && _uiState.value.appState == AppState.COMMAND_LISTENING) {
                isCommandFinishPending = false
                isUserCommandActive = false
                _uiState.value = _uiState.value.copy(
                    appState = AppState.IDLE,
                    statusText = "I didn't hear anything. Tap to speak or say 'Hey BlindSight'."
                )
                resumeWakeWordAfterCommand()
            }
        }
    }

    fun detectSpokenLanguage(text: String): SupportedLanguage {
        // 1. Script checks for the 4 strictly locked languages
        if (text.any { it in '\u0A00'..'\u0A7F' }) {
            return SupportedLanguage.PUNJABI
        }
        if (text.any { it in '\u0980'..'\u09FF' }) {
            return SupportedLanguage.BENGALI
        }
        if (text.any { it in '\u0900'..'\u097F' }) {
            return SupportedLanguage.HINDI
        }

        // 2. Phonetic / Transliterated keyword matching
        val low = text.lowercase()
        val punjabiKeywords = Regex(
            "\\b(kivein|kiddan|kithe|daso|dasso|aaho|hanji|sat sri akal|tusi|tuhada|saamne|agay|chalo|veere|paji|hor)\\b",
            RegexOption.IGNORE_CASE
        )
        if (punjabiKeywords.containsMatchIn(low)) {
            return SupportedLanguage.PUNJABI
        }

        val bengaliKeywords = Regex(
            "\\b(kemon|kothay|bolo|shunun|dorkar|amake|amar|thik|dhonnobad|namaskar|samne|aage)\\b",
            RegexOption.IGNORE_CASE
        )
        if (bengaliKeywords.containsMatchIn(low)) {
            return SupportedLanguage.BENGALI
        }

        val hindiKeywords = Regex(
            "\\b(kya|kaise|kahan|kidhar|batao|dekho|mera|meri|mere|mujhe|aage|samne|hai|hain|ho|nahi|mat|chalo|rasta|seedhe|kripya|namaste|shukriya|kaun|kab|kyun|chahiye|aur|pe|par|yeh|woh|karo|bataiye|dikhaye|ruko|bhai)\\b",
            RegexOption.IGNORE_CASE
        )
        if (hindiKeywords.containsMatchIn(low)) {
            return SupportedLanguage.HINDI
        }

        return SupportedLanguage.ENGLISH
    }

    fun finishListeningAndProcess() {
        if (_uiState.value.appState != AppState.COMMAND_LISTENING) return

        cancelSystemCommandTimeout()
        directCaptureGeneration++
        directStartPending = false
        isCommandFinishPending = false

        if (isDirectCommandCapture && directAudioRecorder?.recording != true) {
            // The user tapped again before the recognizer handoff completed.
            // There is no audio to send; just return to standby cleanly.
            isDirectCommandCapture = false
            isUserCommandActive = false
            _uiState.value = _uiState.value.copy(
                appState = AppState.IDLE,
                statusText = "Listening stopped. Tap to speak again."
            )
            speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
            return
        }

        val wavBytes = directAudioRecorder?.stopRecording() ?: ByteArray(0)
        hapticHelper.vibrateConfirm()
        ttsHelper?.playEarcon(TtsHelper.EarconType.OK)

        _uiState.value = _uiState.value.copy(
            appState = AppState.THINKING,
            statusText = "Transcribing voice…"
        )

        viewModelScope.launch {
            var recognizedText = ""
            var transcription: com.example.data.repository.CompanionRepository.SpeechTranscriptionResult? = null

            // 1. Send the recorded command to direct Groq when a user key is
            // configured, and to the gateway's /api/transcribe otherwise. The
            // gateway supplies the provider key for a keyless phone.
            if (wavBytes.isNotEmpty() && wavBytes.size > 800) {
                val result = repository.transcribeSpeech(wavBytes, _uiState.value.language)
                transcription = result
                if (!result.text.isNullOrBlank()) {
                    recognizedText = result.text.trim()
                }
            }

            // 2. If nothing recognized, distinguish no audio from a service
            // failure. Saying "I didn't hear anything" for an HTTP/key/gateway
            // failure sends the user to repeat a question nobody could process.
            if (recognizedText.isBlank()) {
                val capturedAudio = wavBytes.size > 800
                val serviceFailed = capturedAudio && transcription?.serviceSucceeded != true
                val message = if (!serviceFailed) {
                    if (_uiState.value.language == SupportedLanguage.HINDI) {
                        "मुझे कोई आवाज़ सुनाई नहीं दी। कृपया फिर से बोलें।"
                    } else {
                        "I didn't hear anything. Tap to speak or say 'Hey BlindSight'."
                    }
                } else {
                    if (_uiState.value.language == SupportedLanguage.HINDI) {
                        "आपकी आवाज़ रिकॉर्ड हुई, लेकिन उसे टेक्स्ट में बदलने की सेवा उपलब्ध नहीं है। इंटरनेट या BlindSight गेटवे जाँचें।"
                    } else {
                        "I recorded your voice, but speech-to-text is unavailable. Check your internet connection or BlindSight gateway."
                    }
                }
                isDirectCommandCapture = false
                isUserCommandActive = false
                _uiState.value = _uiState.value.copy(
                    appState = AppState.IDLE,
                    statusText = message
                )
                speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
                return@launch
            }

            isDirectCommandCapture = false
            isUserCommandActive = false
            _uiState.value = _uiState.value.copy(
                heardText = recognizedText,
                statusText = "Processing: \"$recognizedText\""
            )

            processPrompt(recognizedText)
        }
    }

    fun onSpeechResult(spokenText: String) {
        val trimmed = spokenText.trim()
        if (trimmed.isEmpty()) return
        cancelSystemCommandTimeout()
        isCommandFinishPending = false

        // 1. STANDBY_PAUSED State Gate: Strictly listen for resume wake intents while paused
        if (_uiState.value.isStandbyPaused || _uiState.value.appState == AppState.STANDBY_PAUSED) {
            val resumeRegex = Regex(
                "\\b(?:resume|continue|start|chalo|shuru\\s*karo|wake\\s*up|unpause|shuru|chal|आगे\\s*बढ़ो|शुरू\\s*करो|चालू\\s*करो)\\b",
                RegexOption.IGNORE_CASE
            )
            if (resumeRegex.containsMatchIn(trimmed)) {
                resumeFromStandby()
            }
            // Ignore any general chatter while paused without freezing speech recognition!
            return
        }

        // Comprehensive phonetic regex for wake word: "hey assistant", "assistant", "hey blindsight", "blindsight", "havelinesight", etc.
        val wakeRegex = Regex(
            "^(?:hey|a|ay|ey|hi|hello|ok|okay|the|i|हे|नमस्ते)?\\s*(?:blind\\s*sight|blind\\s*side|blind\\s*site|blindsight|blind\\s*light|line\\s*sight|have\\s*line\\s*sight|havelinesight|heavy\\s*line\\s*sight|assistant|ally|buddy|ब्लाइंड\\s*साइट|ब्लाइंडसाइट|असिस्टेंट)\\b",
            RegexOption.IGNORE_CASE
        )

        val match = wakeRegex.find(trimmed)
        val isWakeTriggered = match != null && match.range.first == 0
        var cleanPrompt = if (isWakeTriggered) {
            trimmed.substring(match!!.range.last + 1).trim().removePrefix(",").trim()
        } else {
            trimmed
        }

        // 1. Wake word alone: "Hey BlindSight" / "a blindsight" / "blindsight"
        if (isWakeTriggered && cleanPrompt.isEmpty()) {
            isUserCommandActive = true
            hapticHelper.vibrateConfirm()
            if (speechRecognizerHelper?.isAvailable() == true) {
                // The current onResults callback will re-arm the recognizer.
                // Keep the same mic client instead of stopping it and opening
                // AudioRecord for the follow-up question.
                isDirectCommandCapture = false
                _uiState.value = _uiState.value.copy(
                    appState = AppState.COMMAND_LISTENING,
                    statusText = "I'm listening… Go ahead, say your question."
                )
                armSystemCommandTimeout()
            } else {
                ttsHelper?.playEarcon(TtsHelper.EarconType.WAKE)
                startDirectCommandCapture()
            }
            return
        }

        val promptToProcess = cleanPrompt

        // In continuous all-in-one mode, only drop if this is unprompted room noise in standby
        val shouldProcess = isWakeTriggered || isUserCommandActive || _uiState.value.appState == AppState.COMMAND_LISTENING
        if (!shouldProcess) {
            // Room noise/ambient speech - ignore quietly and continue standby listening
            return
        }
        isUserCommandActive = false

        // Automatically detect spoken language
        val detected = detectSpokenLanguage(promptToProcess)
        if (detected != _uiState.value.language) {
            _uiState.value = _uiState.value.copy(language = detected)
            ttsHelper?.setLanguage(detected)
        }

        hapticHelper.vibrateConfirm()
        _uiState.value = _uiState.value.copy(
            heardText = promptToProcess,
            appState = AppState.THINKING,
            statusText = "Processing: \"$promptToProcess\""
        )
        // Hard mute mic during thinking to enforce atomic IDLE -> THINKING -> SPEAKING mutex
        speechRecognizerHelper?.pauseListening()
        directAudioRecorder?.stopRecording()
        ttsHelper?.playEarcon(TtsHelper.EarconType.OK)

        viewModelScope.launch {
            processPrompt(promptToProcess)
        }
    }

    private suspend fun processPrompt(prompt: String) {
        val low = prompt.lowercase()

        // Stop word check
        if (low in listOf("stop", "be quiet", "quiet", "cancel", "shush")) {
            stopSpeaking()
            return
        }

        // Add user turn
        repository.addMessage(isUser = true, text = prompt)

        // 1. Check local offline command (Google Assistant Offline Clone)
        val localRes = repository.evaluateLocalCommand(prompt, _uiState.value.language)
        if (localRes != null) {
            if (localRes.newLanguage != null) {
                setLanguage(localRes.newLanguage)
            }
            repository.addMessage(isUser = false, text = localRes.reply)
            _uiState.value = _uiState.value.copy(
                appState = AppState.SPEAKING,
                statusText = localRes.reply
            )
            speak(localRes.reply)
            return
        }

        // 2. Vision / Camera query check: if the user asks what they are looking
        // at, what is in front, what they are holding, or whether it is safe to walk:
        val isVisualQuery = Regex(
            "\\b(describe|look|see|holding|in front|ahead|around|what is this|what's this|what are these|what is that|what's that|read|sign|color|colour|door|obstacle|camera|view|walk|safe|clear|path|guide|सामने|आगे|देखो|दिख|पढ़ो|पहचानो|क्या है|रास्ता|चलूं|सुरक्षित)\\b",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(low)
        // This also used to test whether a Camera tab was selected. Nothing ever
        // set a tab - the switcher had no callers and no UI read the value - so
        // that clause could never be true. The tab system is gone rather than
        // left announcing screens that do not exist.

        if (isVisualQuery) {
            describeScene(customPrompt = prompt)
            return
        }

        // 3. Ultra-Fast Frontier AI Companion via Groq (120B parameter, sub-second latency, zero quota lockout)
        val groqReply = repository.queryGroq(prompt, lang = _uiState.value.language)
        val reply = if (!groqReply.isNullOrBlank()) {
            groqReply
        } else {
            // 4. Fallback to Gemini Multimodal / Deep QA if configured
            val geminiReply = repository.queryGemini(prompt, lang = _uiState.value.language)
            if (!geminiReply.isNullOrBlank()) {
                geminiReply
            } else {
                buildConversationalAnswer(prompt)
            }
        }

        // Process actions and deliver response
        handleAiResponseWithActions(reply)
    }

    fun triggerConfirmEmotion() {
        hapticHelper.vibrateConfirm()
        _uiState.value = _uiState.value.copy(appState = AppState.CONFIRMING)
        viewModelScope.launch {
            delay(1200L)
            if (_uiState.value.appState == AppState.CONFIRMING) {
                _uiState.value = _uiState.value.copy(appState = AppState.IDLE)
            }
        }
    }

    fun triggerCautionEmotion() {
        hapticHelper.vibrateWarning()
        _uiState.value = _uiState.value.copy(appState = AppState.CAUTION)
    }

    fun cycleLanguage() {
        val all = SupportedLanguage.entries
        val nextIdx = (all.indexOf(_uiState.value.language) + 1) % all.size
        setLanguage(all[nextIdx])
    }

    fun toggleDarkMode() {
        val newVal = !_uiState.value.isDarkMode
        _uiState.value = _uiState.value.copy(isDarkMode = newVal)
        hapticHelper.vibrateConfirm()
    }

    fun enterStandbyPaused() {
        ttsHelper?.stop()
        _uiState.value = _uiState.value.copy(
            appState = AppState.STANDBY_PAUSED,
            isStandbyPaused = true,
            statusText = "Paused. Say 'Resume' to continue."
        )
        // Keep the speech recognizer active in continuous mode so "resume" works!
        speechRecognizerHelper?.isContinuousMode = true
        speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
    }

    fun resumeFromStandby() {
        _uiState.value = _uiState.value.copy(
            appState = AppState.IDLE,
            isStandbyPaused = false,
            statusText = "BlindSight active. Tap lower glass to speak."
        )
        hapticHelper.vibrateConfirm()
        ttsHelper?.playEarcon(TtsHelper.EarconType.OK)
        val resumeMsg = if (_uiState.value.language == SupportedLanguage.HINDI) "दोबारा शुरू किया गया।" else "Resumed."
        deliverSpokenReply(resumeMsg)
    }

    fun onTactileSingleTap() {
        val currentState = _uiState.value.appState
        if (currentState == AppState.STANDBY_PAUSED || _uiState.value.isStandbyPaused) {
            resumeFromStandby()
            return
        }
        if (currentState == AppState.SPEAKING) {
            stopSpeaking()
            return
        }
        if (currentState == AppState.COMMAND_LISTENING) {
            if (isDirectCommandCapture) {
                finishListeningAndProcess()
            } else {
                // The system recognizer returns the result asynchronously.
                // Let it finalize the utterance instead of pausing and
                // discarding the user's words.
                beginCommandFinish()
            }
            return
        }
        if (currentState == AppState.THINKING) {
            return
        }
        onGiantMicClick()
    }

    fun readVisibleText() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                appState = AppState.THINKING,
                statusText = "Reading text in view…"
            )
            hapticHelper.vibrateConfirm()
            ttsHelper?.playEarcon(TtsHelper.EarconType.WAKE)

            val frameData = repository.captureFreshFrameWithSource()
            val imageBase64 = frameData.bytes?.let { bytes ->
                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            }
            val prompt = "Read all text, signs, labels, or numbers visible in this view clearly. If no text is visible, say 'No text visible'."
            val reply = repository.queryGemini(prompt, imageBase64, _uiState.value.language)
                ?: repository.queryGroq(prompt, _uiState.value.language)
                ?: "No text detected."

            handleAiResponseWithActions(reply)
        }
    }

    fun setShowSettingsDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showSettingsDialog = show)
    }

    fun setShowHistoryDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showHistoryDialog = show)
    }

    fun setShowTelemetryModal(show: Boolean) {
        _uiState.value = _uiState.value.copy(showTelemetryModal = show)
    }

    private fun handleAiResponseWithActions(rawReply: String) {
        var text = rawReply

        // 1. Navigation Action: [ACTION:NAVIGATE <destination>] or NAVIGATE_TO: <destination>
        val navRegex = Regex("\\[ACTION:NAVIGATE\\s+([^\\]]+)\\]|NAVIGATE_TO:\\s*(.+)", RegexOption.IGNORE_CASE)
        val navMatch = navRegex.find(rawReply)
        if (navMatch != null) {
            val destination = (navMatch.groupValues[1].ifBlank { navMatch.groupValues[2] })
                .replace(Regex("[*._#`\n\r]"), "").trim()
            text = text.replace(navMatch.value, "").trim()
            repository.openGoogleMaps(destination)
            triggerConfirmEmotion()
            val navNotice = when (_uiState.value.language) {
                SupportedLanguage.HINDI -> "$destination के लिए गूगल मैप्स पर पैदल नेविगेशन शुरू हो रहा है।"
                SupportedLanguage.PUNJABI -> "$destination ਲਈ ਗੂਗਲ ਮੈਪਸ 'ਤੇ ਪੈਦਲ ਨੇਵੀਗੇਸ਼ਨ ਸ਼ੁਰੂ ਹੋ ਰਹੀ ਹੈ।"
                SupportedLanguage.BENGALI -> "$destination এর জন্য গুগল ম্যাপে হাঁটার নেভিগেশন শুরু হচ্ছে।"
                else -> "Starting walking navigation to $destination on Google Maps."
            }
            val combined = if (text.isNotBlank()) "$text $navNotice" else navNotice
            deliverSpokenReply(combined)
            return
        }

        // 2. Settings Action: [ACTION:GO_TO_SETTINGS]
        val settingsRegex = Regex("\\[ACTION:GO_TO_SETTINGS\\]", RegexOption.IGNORE_CASE)
        if (settingsRegex.containsMatchIn(rawReply)) {
            text = text.replace(settingsRegex, "").trim()
            _uiState.value = _uiState.value.copy(showSettingsDialog = true)
            triggerConfirmEmotion()
        }

        // 3. Home Action: [ACTION:GO_TO_HOME]
        val homeRegex = Regex("\\[ACTION:GO_TO_HOME\\]", RegexOption.IGNORE_CASE)
        if (homeRegex.containsMatchIn(rawReply)) {
            text = text.replace(homeRegex, "").trim()
            _uiState.value = _uiState.value.copy(
                showSettingsDialog = false,
                showHistoryDialog = false,
                showTelemetryModal = false
            )
            triggerConfirmEmotion()
        }

        // 4. History Action: [ACTION:SHOW_HISTORY]
        val historyRegex = Regex("\\[ACTION:SHOW_HISTORY\\]", RegexOption.IGNORE_CASE)
        if (historyRegex.containsMatchIn(rawReply)) {
            text = text.replace(historyRegex, "").trim()
            _uiState.value = _uiState.value.copy(showHistoryDialog = true)
            triggerConfirmEmotion()
        }

        // 5. Telemetry Action: [ACTION:SHOW_TELEMETRY]
        val telemetryRegex = Regex("\\[ACTION:SHOW_TELEMETRY\\]", RegexOption.IGNORE_CASE)
        if (telemetryRegex.containsMatchIn(rawReply)) {
            text = text.replace(telemetryRegex, "").trim()
            _uiState.value = _uiState.value.copy(showTelemetryModal = true)
            triggerConfirmEmotion()
        }

        // 6. Clear History Action: [ACTION:CLEAR_HISTORY]
        val clearHistoryRegex = Regex("\\[ACTION:CLEAR_HISTORY\\]", RegexOption.IGNORE_CASE)
        if (clearHistoryRegex.containsMatchIn(rawReply)) {
            text = text.replace(clearHistoryRegex, "").trim()
            clearConversationHistory()
            triggerConfirmEmotion()
        }

        // 7. Pause Action: [ACTION:PAUSE]
        val pauseRegex = Regex("\\[ACTION:PAUSE\\]", RegexOption.IGNORE_CASE)
        if (pauseRegex.containsMatchIn(rawReply)) {
            text = text.replace(pauseRegex, "").trim()
            enterStandbyPaused()
            triggerConfirmEmotion()
            val pauseMsg = if (_uiState.value.language == SupportedLanguage.HINDI) "पॉज़ किया गया। जारी रखने के लिए रेज़्यूम कहें।" else "Paused. Say resume to continue."
            deliverSpokenReply(pauseMsg)
            return
        }

        // 8. Resume Action: [ACTION:RESUME]
        val resumeRegex = Regex("\\[ACTION:RESUME\\]", RegexOption.IGNORE_CASE)
        if (resumeRegex.containsMatchIn(rawReply)) {
            text = text.replace(resumeRegex, "").trim()
            resumeFromStandby()
            return
        }

        // 9. Repeat Action: [ACTION:REPEAT]
        val repeatRegex = Regex("\\[ACTION:REPEAT\\]", RegexOption.IGNORE_CASE)
        if (repeatRegex.containsMatchIn(rawReply)) {
            text = text.replace(repeatRegex, "").trim()
            val lastAssistantMsg = repository.history.value.lastOrNull { !it.isUser }?.text
            if (!lastAssistantMsg.isNullOrBlank()) {
                deliverSpokenReply(lastAssistantMsg)
                return
            }
        }

        // 10. Flashlight Action: [ACTION:TORCH_ON] or [ACTION:TORCH ON] / [ACTION:TORCH_OFF] or [ACTION:TORCH OFF]
        val torchOnRegex = Regex("\\[ACTION:TORCH_?ON\\]|\\[ACTION:TORCH\\s+ON\\]", RegexOption.IGNORE_CASE)
        val torchOffRegex = Regex("\\[ACTION:TORCH_?OFF\\]|\\[ACTION:TORCH\\s+OFF\\]", RegexOption.IGNORE_CASE)
        if (torchOnRegex.containsMatchIn(rawReply)) {
            text = text.replace(torchOnRegex, "").trim()
            repository.setTorch(true)
            triggerConfirmEmotion()
        } else if (torchOffRegex.containsMatchIn(rawReply)) {
            text = text.replace(torchOffRegex, "").trim()
            repository.setTorch(false)
            triggerConfirmEmotion()
        }

        // 11. Switch Camera: [ACTION:SWITCH_CAMERA]
        val switchCamRegex = Regex("\\[ACTION:SWITCH_CAMERA\\]", RegexOption.IGNORE_CASE)
        if (switchCamRegex.containsMatchIn(rawReply)) {
            text = text.replace(switchCamRegex, "").trim()
            val isFront = repository.switchCamera()
            val camNotice = if (isFront) "Switched to front camera." else "Switched to back camera."
            text = if (text.isNotBlank()) "$text $camNotice" else camNotice
            triggerConfirmEmotion()
        }

        // 12. Language Action: [ACTION:SET_LANGUAGE <en|hi|pa|bn>]
        val langRegex = Regex("\\[ACTION:SET_LANGUAGE\\s+([a-zA-Z]+)\\]", RegexOption.IGNORE_CASE)
        val langMatch = langRegex.find(rawReply)
        if (langMatch != null) {
            val code = langMatch.groupValues[1].lowercase().trim()
            text = text.replace(langMatch.value, "").trim()
            val targetLang = when {
                code.startsWith("hi") -> SupportedLanguage.HINDI
                code.startsWith("pa") -> SupportedLanguage.PUNJABI
                code.startsWith("bn") -> SupportedLanguage.BENGALI
                else -> SupportedLanguage.ENGLISH
            }
            setLanguage(targetLang)
            triggerConfirmEmotion()
        }

        // 13. Text Reading Action: [ACTION:READ_TEXT]
        val readTextRegex = Regex("\\[ACTION:READ_TEXT\\]", RegexOption.IGNORE_CASE)
        if (readTextRegex.containsMatchIn(rawReply)) {
            text = text.replace(readTextRegex, "").trim()
            readVisibleText()
            return
        }

        // 14. Surroundings / Describe Scene Action: [ACTION:DESCRIBE_SCENE]
        val describeRegex = Regex("\\[ACTION:DESCRIBE_SCENE\\]", RegexOption.IGNORE_CASE)
        if (describeRegex.containsMatchIn(rawReply)) {
            text = text.replace(describeRegex, "").trim()
            describeScene()
            return
        }

        // 15. Safe Phone Control: Set Alarm [ACTION:SET_ALARM:hour:minute:label]
        val alarmRegex = Regex("\\[ACTION:SET_ALARM:(\\d+):(\\d+)(?::([^\\]]+))?\\]", RegexOption.IGNORE_CASE)
        val alarmMatch = alarmRegex.find(rawReply)
        if (alarmMatch != null) {
            val hour = alarmMatch.groupValues[1].toIntOrNull() ?: 7
            val min = alarmMatch.groupValues[2].toIntOrNull() ?: 0
            val label = alarmMatch.groupValues.getOrNull(3)?.trim() ?: "BlindSight Alarm"
            text = text.replace(alarmMatch.value, "").trim()
            com.example.service.PhoneControlHelper.setAlarm(getApplication(), hour, min, label)
            triggerConfirmEmotion()
        }

        // 16. Safe Phone Control: Set Timer [ACTION:SET_TIMER:seconds:label]
        val timerRegex = Regex("\\[ACTION:SET_TIMER:(\\d+)(?::([^\\]]+))?\\]", RegexOption.IGNORE_CASE)
        val timerMatch = timerRegex.find(rawReply)
        if (timerMatch != null) {
            val seconds = timerMatch.groupValues[1].toIntOrNull() ?: 60
            val label = timerMatch.groupValues.getOrNull(2)?.trim() ?: "BlindSight Timer"
            text = text.replace(timerMatch.value, "").trim()
            com.example.service.PhoneControlHelper.setTimer(getApplication(), seconds, label)
            triggerConfirmEmotion()
        }

        // 17. Safe Phone Control: Call Contact or Number [ACTION:CALL:target]
        val callRegex = Regex("\\[ACTION:CALL:([^\\]]+)\\]", RegexOption.IGNORE_CASE)
        val callMatch = callRegex.find(rawReply)
        if (callMatch != null) {
            val target = callMatch.groupValues[1].trim()
            text = text.replace(callMatch.value, "").trim()
            val callResult = com.example.service.PhoneControlHelper.makeCall(getApplication(), target)
            if (text.isBlank()) {
                text = callResult
            }
            triggerConfirmEmotion()
        }

        // 18. Safe Phone Control: Set Reminder [ACTION:SET_REMINDER:text]
        val reminderRegex = Regex("\\[ACTION:SET_REMINDER:([^\\]]+)\\]", RegexOption.IGNORE_CASE)
        val reminderMatch = reminderRegex.find(rawReply)
        if (reminderMatch != null) {
            val reminderContent = reminderMatch.groupValues[1].trim()
            text = text.replace(reminderMatch.value, "").trim()
            com.example.service.PhoneControlHelper.setReminder(getApplication(), reminderContent)
            triggerConfirmEmotion()
        }

        // 19. Safe Phone Control: Open App [ACTION:OPEN_APP:app_name]
        val openAppRegex = Regex("\\[ACTION:OPEN_APP:([^\\]]+)\\]", RegexOption.IGNORE_CASE)
        val openAppMatch = openAppRegex.find(rawReply)
        if (openAppMatch != null) {
            val appQuery = openAppMatch.groupValues[1].trim()
            text = text.replace(openAppMatch.value, "").trim()
            val launchedName = com.example.service.PhoneControlHelper.launchApp(getApplication(), appQuery)
            if (launchedName != null && text.isBlank()) {
                text = "Opening $launchedName."
            }
            triggerConfirmEmotion()
        }

        // Strip any other stray [ACTION:...] tags
        text = text.replace(Regex("\\[ACTION:.*?\\]"), "").trim()
        if (text.isBlank()) {
            // A blank reply means nothing was understood or returned. It must
            // never be turned into a "path is clear" claim: that would invent
            // safety for a blind user. Fail loudly instead.
            text = when (_uiState.value.language) {
                SupportedLanguage.HINDI -> "मेरे पास बताने के लिए कुछ नहीं है। दृश्य का विश्लेषण नहीं हुआ। कृपया फिर से पूछें।"
                SupportedLanguage.PUNJABI -> "ਮੇਰੇ ਕੋਲ ਦੱਸਣ ਲਈ ਕੁਝ ਨਹੀਂ ਹੈ। ਦ੍ਰਿਸ਼ ਦੀ ਜਾਂਚ ਨਹੀਂ ਹੋਈ। ਕਿਰਪਾ ਕਰਕੇ ਦੁਬਾਰਾ ਪੁੱਛੋ।"
                SupportedLanguage.BENGALI -> "বলার মতো কিছু নেই। দৃশ্যটি বিশ্লেষণ হয়নি। অনুগ্রহ করে আবার জিজ্ঞাসা করুন।"
                else -> "I have nothing to report. The scene was not analysed. Please ask again."
            }
        }

        deliverSpokenReply(text)
    }

    private fun deliverSpokenReply(text: String) {
        repository.addMessage(isUser = false, text = text)
        _uiState.value = _uiState.value.copy(
            appState = AppState.SPEAKING,
            statusText = text
        )
        speak(text)
    }

    private fun buildConversationalAnswer(prompt: String): String {
        val facts = repository.facts.value
        val low = prompt.lowercase().trim()
        val memPrefix = if (facts.isNotEmpty()) "According to your saved memory: ${facts.first().text}. " else ""

        // Contextual pattern fallbacks if Gemini is unreachable or rate-limited
        if (low.contains("name") || low.contains("who are you") || low.contains("who made you") || low.contains("kaun ho")) {
            return if (_uiState.value.language == SupportedLanguage.HINDI) {
                "${memPrefix}मेरा नाम ब्लाइंडसाइट है। मैं दृष्टिबाधित उपयोगकर्ताओं के लिए बनाया गया आपका व्यक्तिगत विज़न गाइड और वॉयस साथी हूँ।"
            } else {
                "${memPrefix}I am BlindSight, your dedicated assistive navigation companion and AI voice assistant."
            }
        }
        if (low.contains("creator") || low.contains("who created") || low.contains("who made")) {
            return "BlindSight was created by Aagastaya Verma and Lavyansh Verma to support independent mobility for blind and low-vision people."
        }
        if (low.contains("joke") || low.contains("funny") || low.contains("chutkula") || low.contains("laugh")) {
            val jokesEn = listOf(
                "Why don't scientists trust atoms? Because they make up everything!",
                "Why did the computer go to the eye doctor? Because it needed to improve its web-sight!",
                "Why do programmers prefer dark mode? Because light attracts bugs!",
                "What is an astronaut's favorite key on a computer? The space bar!"
            )
            val jokesHi = listOf(
                "संजू डॉक्टर के पास गया: डॉक्टर साहब, चाय पीते वक्त दाईं आँख में दर्द होता है। डॉक्टर: चाय पीते समय कप से चम्मच निकाल लिया करो!",
                "टीचर: संजू, न्यूटन का चौथा नियम बताओ? संजू: जब परीक्षा कठिन हो, तो नींद बहुत गहरी आती है!"
            )
            return if (_uiState.value.language == SupportedLanguage.HINDI) jokesHi.random() else jokesEn.random()
        }
        if (low.contains("hello") || low.contains("hi") || low.contains("hey") || low.contains("namaste")) {
            return if (_uiState.value.language == SupportedLanguage.HINDI) {
                "${memPrefix}नमस्ते! ब्लाइंडसाइट सक्रिय और सतर्क है। मैं आपकी क्या मदद करूँ?"
            } else {
                "${memPrefix}Hello! BlindSight is active and ready to assist with guidance, questions, or checking obstacles."
            }
        }
        if (low.contains("how are you") || low.contains("kaise ho")) {
            return if (_uiState.value.language == SupportedLanguage.HINDI) {
                "मैं बहुत अच्छा हूँ और सभी सेंसर सक्रिय हैं! आप कैसे हैं?"
            } else {
                "I'm feeling great and all navigation sensors are alert! How are you doing today?"
            }
        }
        if (low.contains("thank") || low.contains("dhanyawad") || low.contains("shukriya")) {
            return "You're very welcome! Let me know if you need any directions or help."
        }
        if (low.contains("time") || low.contains("clock") || low.contains("samay")) {
            val t = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            return "The current time is $t."
        }
        if (low.contains("battery") || low.contains("charge")) {
            return repository.getBatteryStatus()
        }

        return when (_uiState.value.language) {
            SupportedLanguage.HINDI ->
                "${memPrefix}यह बहुत अच्छा विचार है! मैं हर कदम पर आपकी मदद और सुरक्षा के लिए तैयार हूँ। आप मुझसे समय, बैटरी, या आगे देखने के लिए कह सकते हैं।"
            SupportedLanguage.PUNJABI ->
                "${memPrefix}ਇਹ ਬਹੁਤ ਵਧੀਆ ਸਵਾਲ ਹੈ! ਮੈਂ ਹਰ ਕਦਮ 'ਤੇ ਤੁਹਾਡੀ ਮਦਦ ਲਈ ਤਿਆਰ ਹਾਂ। ਤੁਸੀਂ ਮੈਨੂੰ ਰਸਤਾ, ਸਮਾਂ, ਬੈਟਰੀ ਜਾਂ ਸਾਹਮਣੇ ਦੇਖਣ ਲਈ ਕਹਿ ਸਕਦੇ ਹੋ।"
            SupportedLanguage.BENGALI ->
                "${memPrefix}খুব সুন্দর প্রশ্ন! আমি প্রতিটি পদক্ষেপে আপনাকে সাহায্য করার জন্য প্রস্তুত। আপনি সময়, ব্যাটারি, বা সামনের দৃশ্য বর্ণনা করতে বলতে পারেন।"
            else ->
                "${memPrefix}That is a thoughtful question! I am right here walking with you. You can ask me for directions, check your battery or time, or say 'describe the scene' anytime."
        }
    }

    fun describeScene(customPrompt: String? = null) {
        hapticHelper.vibrateConfirm()
        ttsHelper?.playEarcon(TtsHelper.EarconType.WAKE)
        val initialStatus = if (_uiState.value.isHardwareGlassesConnected) {
            if (_uiState.value.language == SupportedLanguage.HINDI) "स्मार्ट चश्मे के कैमरे से दृश्य देखा जा रहा है…" else "Scanning scene with smart glasses camera…"
        } else {
            if (_uiState.value.language == SupportedLanguage.HINDI) "मोबाइल बैक कैमरे से आगे का दृश्य देखा जा रहा है…" else "Using mobile back camera to inspect path ahead…"
        }
        _uiState.value = _uiState.value.copy(
            isCameraScanning = true,
            statusText = initialStatus
        )

        viewModelScope.launch {
            val result = repository.generateSceneDescription(
                language = _uiState.value.language,
                customPrompt = customPrompt
            )
            _uiState.value = _uiState.value.copy(
                isCameraScanning = false,
                latestFrameBytes = result.frameBytes,
                latestFrameSource = result.cameraSource,
                isHardwareGlassesConnected = (result.cameraSource == CameraSource.HARDWARE_GLASSES) || _uiState.value.isHardwareGlassesConnected,
                appState = AppState.SPEAKING,
                statusText = result.description
            )
            repository.addMessage(isUser = false, text = result.description)
            speak(result.description)
        }
    }

    fun togglePhoneCameraFallback() {
        val newVal = !_uiState.value.isPhoneCameraFallbackEnabled
        repository.setPhoneCameraFallbackEnabled(newVal)
        _uiState.value = _uiState.value.copy(isPhoneCameraFallbackEnabled = newVal)
        hapticHelper.vibrateConfirm()
        val announcement = if (newVal) {
            if (_uiState.value.language == SupportedLanguage.HINDI) {
                "मोबाइल कैमरा फॉलबैक सक्षम है। जब भी विज़न स्कैन होगा, मैं बोलकर सूचित करूंगा।"
            } else {
                "Mobile camera fallback enabled. BlindSight will announce 'Using your mobile back camera' whenever scanning."
            }
        } else {
            if (_uiState.value.language == SupportedLanguage.HINDI) {
                "मोबाइल कैमरा फॉलबैक बंद है। केवल स्मार्ट चश्मे का उपयोग होगा।"
            } else {
                "Mobile camera fallback disabled. BlindSight will only use smart glasses camera."
            }
        }
        _uiState.value = _uiState.value.copy(statusText = announcement)
        speak(announcement)
    }

    fun speakHardwareStatus() {
        hapticHelper.vibrateTap()
        viewModelScope.launch {
            val connected = repository.checkHardwareConnection()
            _uiState.value = _uiState.value.copy(isHardwareGlassesConnected = connected)
            val isGlasses = connected || _uiState.value.isHardwareGlassesConnected
            val isFallback = _uiState.value.isPhoneCameraFallbackEnabled
            val lang = _uiState.value.language
            val status = if (lang == SupportedLanguage.HINDI) {
                val glasses = if (isGlasses) "स्मार्ट चश्मा कनेक्टेड है।" else "स्मार्ट चश्मा कनेक्ट नहीं है।"
                val camera = if (isGlasses) "स्मार्ट चश्मे का कैमरा सक्रिय है।" else if (isFallback) "विज़न के लिए मोबाइल का बैक कैमरा उपयोग में है।" else "मोबाइल कैमरा फॉलबैक बंद है।"
                "हार्डवेयर स्थिति: $glasses $camera दूरी सेंसर ${if (isGlasses) "सक्रिय हैं।" else "कनेक्ट नहीं हैं, कुछ भी नहीं मापा गया।"} माइक्रोफोन ऐप खुला रहने पर वेक वर्ड सुनने के लिए चालू रहता है, और वह ऑडियो पहचान के लिए एंड्रॉइड की स्पीच सेवा को जाता है, डिवाइस पर नहीं रहता। BlindSight के बोलते समय या आपका अनुरोध रिकॉर्ड करते समय सुनना रुक जाता है, और ऐप स्क्रीन से हटने पर एंड्रॉइड माइक्रोफोन बंद कर देता है।"
            } else {
                val glasses = if (isGlasses) "Smart glasses are connected." else "Smart glasses are disconnected."
                val camera = if (isGlasses) "Using smart glasses camera." else if (isFallback) "Mobile back camera is in use with spoken privacy notice." else "Mobile camera fallback is disabled."
                // The glasses use laser time-of-flight sensors, not ultrasonic
                // radar, and the microphone state is not something this line can
                // verify - so neither is claimed any more.
                "Hardware status: $glasses $camera Distance sensors are ${if (isGlasses) "active." else "disconnected, so nothing has been measured."} The microphone stays on while the app is open to hear the wake word, and that audio goes to Android's speech service instead of staying on the device. It pauses while BlindSight speaks or records your request, and Android closes the microphone once the app leaves the screen."
            }
            _uiState.value = _uiState.value.copy(statusText = status)
            speak(status)
        }
    }

    fun setLanguage(lang: SupportedLanguage) {
        _uiState.value = _uiState.value.copy(language = lang)
        ttsHelper?.setLanguage(lang)
        hapticHelper.vibrateConfirm()
        speak(lang.confirmation)
    }


    fun setTextSize(multiplier: Float) {
        _uiState.value = _uiState.value.copy(textSizeMultiplier = multiplier)
        hapticHelper.vibrateTap()
        val label = when (multiplier) {
            1.2f -> "Large text"
            1.45f -> "Extra large text"
            else -> "Normal text"
        }
        speak("Text size: $label.")
    }

    fun toggleHighContrastYellow() {
        val newVal = !_uiState.value.highContrastYellow
        _uiState.value = _uiState.value.copy(highContrastYellow = newVal)
        hapticHelper.vibrateConfirm()
        val status = if (newVal) "High contrast yellow-on-black mode enabled." else "Standard amber theme restored."
        speak(status)
    }

    fun updateSensorDistance(leftCm: Int, centerCm: Int, rightCm: Int, isHardware: Boolean = true) {
        val tel = repository.updateSensors(leftCm, centerCm, rightCm, isHardware = isHardware)
        // Simulated distances must not produce real alarms: a fake critical
        // earcon plus an alert vibration is indistinguishable from a genuine
        // obstacle to someone who cannot look at the screen.
        if (!isHardware) return
        when (tel.alert) {
            ReflexAlert.STOP -> {
                hapticHelper.vibrateAlert()
                ttsHelper?.playEarcon(TtsHelper.EarconType.OBSTACLE_CRITICAL)
            }
            ReflexAlert.STEER_LEFT, ReflexAlert.STEER_RIGHT -> {
                hapticHelper.vibrateAlert()
            }
            ReflexAlert.CAREFUL -> {
                hapticHelper.vibrateTap()
            }
            ReflexAlert.CLEAR -> {}
        }
    }

    fun toggleAutoSweep() {
        val next = !_uiState.value.isAutoSweeping
        _uiState.value = _uiState.value.copy(isAutoSweeping = next)
        hapticHelper.vibrateConfirm()

        if (next) {
            speak("Demo walk enabled. These distances are simulated, not real sensor readings, and no alarms will sound.")
            startAutoSweepLoop()
        } else {
            autoSweepJob?.cancel()
            repository.setHardwareDisconnected()
            speak("Demo walk stopped. The distance sensors are not connected.")
        }
    }

    private fun startAutoSweepLoop() {
        autoSweepJob?.cancel()
        autoSweepJob = viewModelScope.launch {
            var step = 0
            while (_uiState.value.isAutoSweeping) {
                delay(2200)
                step++
                // isHardware = false on purpose: the old default (true) made the
                // demo claim that real glasses were connected, which leaked into
                // the hardware-status answer and the camera source.
                when (step % 5) {
                    0 -> updateSensorDistance(150, 180, 200, isHardware = false)
                    1 -> updateSensorDistance(80, 95, 110, isHardware = false)
                    2 -> updateSensorDistance(35, 60, 120, isHardware = false)
                    3 -> updateSensorDistance(18, 15, 22, isHardware = false)
                    4 -> updateSensorDistance(120, 40, 30, isHardware = false)
                }
            }
        }
    }

    fun addMemoryFact(text: String) {
        val result = repository.addFact(text)
        hapticHelper.vibrateConfirm()
        speak(result)
    }

    fun removeMemoryFact(query: String) {
        val result = repository.forgetFact(query)
        hapticHelper.vibrateTap()
        speak(result)
    }

    fun clearAllMemories() {
        val result = repository.clearAllFacts()
        hapticHelper.vibrateAlert()
        speak(result)
    }

    fun clearConversationHistory() {
        val result = repository.clearHistory()
        hapticHelper.vibrateTap()
        speak(result)
    }

    fun readHelpCommands() {
        hapticHelper.vibrateConfirm()
        val help = "BlindSight Voice Commands: 1. Tap the giant mic to ask questions. 2. Say 'what time is it' or 'battery level'. 3. Say 'turn on flashlight'. 4. Say 'describe' to inspect the surroundings. 5. Say 'remember' followed by an item location. 6. Say 'stop' anytime to silence audio."
        speak(help)
    }

    fun connectGlassesBle() = glassesBle.connect()

    fun disconnectGlassesBle() = glassesBle.disconnect()

    /** Permissions this Android version really needs to find the glasses. */
    fun blePermissions(): Array<String> =
        com.example.service.GlassesBleClient.requiredPermissions()

    /**
     * Sends Wi-Fi + Pi address to the glasses over BLE. The phone keeps its own
     * network the whole time, which is why this exists instead of the captive
     * portal (joining the ESP32 hotspot used to drop the phone's internet).
     */
    fun provisionGlasses(ssid: String, password: String, edgeIp: String, edgePort: Int) {
        val sent = glassesBle.provision(ssid, password, edgeIp, edgePort)
        if (sent) {
            hapticHelper.vibrateConfirm()
            speak("Sending the network details to the glasses.")
        }
        // When sent is false the client already produced a spoken reason.
    }

    fun announceBlePermissionDenied() {
        val msg = "Bluetooth permission was not granted, so this phone cannot hear the " +
            "glasses warnings. Allow Bluetooth in the permission prompt, then tap Connect again."
        _uiState.value = _uiState.value.copy(bleError = msg)
        speak(msg)
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        _uiState.value = _uiState.value.copy(
            appState = AppState.SPEAKING,
            statusText = text
        )
        // Hard mute mic inputs the millisecond speech begins. Invalidate any
        // pending recorder handoff so it cannot open the mic during TTS.
        cancelSystemCommandTimeout()
        directCaptureGeneration++
        directStartPending = false
        isDirectCommandCapture = false
        speechRecognizerHelper?.pauseListening()
        directAudioRecorder?.stopRecording()

        ttsHelper?.speak(text) {
            _uiState.value = _uiState.value.copy(
                appState = AppState.IDLE,
                statusText = "Listening for \"Hey BlindSight\" or tap the center button."
            )
            onDone?.invoke()
            // 450ms post-speech guard buffer prevents capturing assistant's room echo
            viewModelScope.launch {
                delay(450L)
                if (_uiState.value.appState == AppState.IDLE) {
                    speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
                }
            }
        }
    }

    fun stopSpeaking() {
        ttsHelper?.stop()
        hapticHelper.vibrateTap()
        _uiState.value = _uiState.value.copy(
            appState = AppState.IDLE,
            statusText = "Stopped. Listening for \"Hey BlindSight\"."
        )
        viewModelScope.launch {
            delay(450L)
            if (_uiState.value.appState == AppState.IDLE) {
                speechRecognizerHelper?.resumeListening(_uiState.value.language.code)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoSweepJob?.cancel()
        directCaptureGeneration++
        directAudioRecorder?.stopRecording()
        ttsHelper?.shutdown()
        speechRecognizerHelper?.destroy()
    }
}
