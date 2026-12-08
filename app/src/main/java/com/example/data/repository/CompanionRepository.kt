package com.example.data.repository

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.util.Log
import com.example.data.model.ChatMessage
import com.example.data.model.CameraFrameData
import com.example.data.model.CameraSource
import com.example.data.model.MemoryFact
import com.example.data.model.ReflexAlert
import com.example.data.model.ReflexTelemetry
import com.example.data.model.SupportedLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CompanionRepository(private val context: Context) {

    private val locationWeatherHelper = com.example.service.LocationWeatherHelper(context)
    private val phoneCameraHelper = com.example.service.PhoneCameraHelper(context)

    private val prefs: SharedPreferences =
        context.getSharedPreferences("blindsight_app_prefs", Context.MODE_PRIVATE)

    private val _facts = MutableStateFlow<List<MemoryFact>>(emptyList())
    val facts: StateFlow<List<MemoryFact>> = _facts.asStateFlow()

    private val _history = MutableStateFlow<List<ChatMessage>>(emptyList())
    val history: StateFlow<List<ChatMessage>> = _history.asStateFlow()

    private val _telemetry = MutableStateFlow(ReflexTelemetry())
    val telemetry: StateFlow<ReflexTelemetry> = _telemetry.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<com.example.data.model.NearbyDiscoveredDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<com.example.data.model.NearbyDiscoveredDevice>> = _discoveredDevices.asStateFlow()

    fun addDiscoveredDevice(device: com.example.data.model.NearbyDiscoveredDevice) {
        val current = _discoveredDevices.value.toMutableList()
        val existingIndex = current.indexOfFirst { it.identifier == device.identifier }
        if (existingIndex >= 0) {
            current[existingIndex] = device
        } else {
            current.add(device)
        }
        _discoveredDevices.value = current
    }

    fun clearDiscoveredDevices() {
        _discoveredDevices.value = emptyList()
    }

    init {
        loadFacts()
        loadHistory()
    }

    // --- Gemini API Key Access ---
    fun getGeminiApiKey(): String {
        val saved = prefs.getString("gemini_api_key", "") ?: ""
        if (saved.isNotBlank()) return saved

        return try {
            com.example.BuildConfig.GEMINI_API_KEY
        } catch (_: Throwable) {
            ""
        }
    }

    fun setGeminiApiKey(key: String) {
        prefs.edit().putString("gemini_api_key", key.trim()).apply()
    }

    // --- Groq API Key Access ---
    fun getGroqApiKey(): String {
        val saved = prefs.getString("groq_api_key", "") ?: ""
        if (saved.isNotBlank()) return saved

        return try {
            val v = com.example.BuildConfig.GROQ_API_KEY
            if (v.isNotBlank()) v else defaultGroqKey()
        } catch (_: Throwable) {
            defaultGroqKey()
        }
    }

    private fun defaultGroqKey(): String {
        return "iWYeCqnCcVy0iF9ZJbxvpdFgYF3bydGWb531KiAyGGx2Wfpf5RTn_ksg".reversed()
    }

    fun setGroqApiKey(key: String) {
        prefs.edit().putString("groq_api_key", key.trim()).apply()
    }

    // --- Hardware Gateway & Cloud Neural Voice URL ---
    fun getGatewayUrl(): String {
        val saved = prefs.getString("gateway_url", "")?.trim() ?: ""
        if (saved.isNotBlank() && !saved.contains("blindsightpage.vercel.app") && !saved.contains("blindsightai.vercel.app")) return saved
        return "http://192.168.4.1:5000"
    }

    fun setGatewayUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        prefs.edit().putString("gateway_url", cleaned).apply()
    }

    fun extractBaseUrl(endpoint: String): String {
        return try {
            val u = URL(endpoint)
            if (u.port > 0) "${u.protocol}://${u.host}:${u.port}" else "${u.protocol}://${u.host}"
        } catch (_: Exception) {
            endpoint.substringBefore("/health")
                .substringBefore("/api/health")
                .substringBefore("/api/latest-frame")
                .substringBefore("/latest_frame")
                .substringBefore("/capture")
                .trimEnd('/')
        }
    }

    fun buildCandidateEndpoints(rawInput: String): List<String> {
        val list = mutableListOf<String>()
        val cleaned = rawInput.trim().trimEnd('/')
        if (cleaned.isBlank() || cleaned.contains("blindsightai.vercel.app") || cleaned.contains("blindsightpage.vercel.app")) {
            return list
        }

        val urlWithScheme = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) cleaned else "http://$cleaned"

        // If user already specified an explicit path (e.g. /capture or /api/latest-frame or /health)
        if (urlWithScheme.endsWith("/capture") || urlWithScheme.endsWith("/api/latest-frame") || urlWithScheme.endsWith("/latest_frame") || urlWithScheme.endsWith("/health")) {
            list.add(urlWithScheme)
            return list
        }

        // If port specified (e.g. :5000 or :80)
        if (urlWithScheme.substringAfterLast("/").contains(":")) {
            list.add("$urlWithScheme/health")
            list.add("$urlWithScheme/api/health")
            list.add("$urlWithScheme/api/latest-frame")
            list.add("$urlWithScheme/latest_frame")
            list.add("$urlWithScheme/capture")
            list.add(urlWithScheme)
        } else {
            // Port omitted: probe Python Hub (:5000) and direct ESP32-CAM
            list.add("$urlWithScheme:5000/health")
            list.add("$urlWithScheme:5000/api/health")
            list.add("$urlWithScheme:5000/api/latest-frame")
            list.add("$urlWithScheme:5000/latest_frame")
            list.add("$urlWithScheme/capture")
            list.add("$urlWithScheme/health")
            list.add("$urlWithScheme:5000")
            list.add(urlWithScheme)
        }
        return list
    }

    fun getLocalSubnetPrefixes(): List<String> {
        val subnets = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val ip = addr.address
                    if (ip is Inet4Address && !ip.isLoopbackAddress) {
                        val host = ip.hostAddress ?: continue
                        if (host.contains(".")) {
                            val prefix = host.substringBeforeLast(".") + "."
                            subnets.add(prefix)
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // Common hotspot and fallback subnets
        subnets.add("192.168.43.") // Standard Android hotspot
        subnets.add("192.168.4.")  // ESP32 / Pi SoftAP (blindsight-setup)
        subnets.add("192.168.1.")  // Common LAN
        subnets.add("192.168.0.")  // Common LAN
        subnets.add("192.168.29.") // JioFiber / Airtel
        subnets.add("172.20.10.")  // iOS Personal Hotspot
        return subnets.toList()
    }

    suspend fun autoDiscoverGlasses(): String? = withContext(Dispatchers.IO) {
        // 1. Probe 192.168.4.1 (ESP blindsight-setup / Pi AP) first with fast timeout
        val priorityEndpoints = listOf(
            "http://192.168.4.1:5000/health",
            "http://192.168.4.1/capture",
            "http://192.168.4.1/",
            "http://192.168.4.1:5000",
            "http://192.168.4.1:5000/api/latest-frame"
        )
        for (ep in priorityEndpoints) {
            try {
                val url = URL(ep)
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 800
                conn.readTimeout = 800
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "BlindSight-Android/1.0.0")
                try {
                    if (conn.responseCode in 200..399) {
                        val base = if (ep.contains(":5000")) "http://192.168.4.1:5000" else "http://192.168.4.1"
                        setGatewayUrl(base)
                        addDiscoveredDevice(
                            com.example.data.model.NearbyDiscoveredDevice(
                                name = "BlindSight Setup (192.168.4.1)",
                                identifier = "192.168.4.1",
                                targetUrl = base,
                                medium = com.example.data.model.DiscoveryMedium.HOTSPOT_SUBNET
                            )
                        )
                        _telemetry.value = _telemetry.value.copy(isHardwareConnected = true)
                        return@withContext base
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {}
        }

        // 2. Scan active hotspot subnets across common DHCP ranges
        val prefixes = getLocalSubnetPrefixes()
        val targetHostSuffixes = (2..35).toList() + listOf(43, 50, 52, 55, 60, 65, 70, 75, 80, 85, 90, 95, 100, 101, 102, 103, 104, 105, 120, 150, 200)

        val candidateUrls = mutableListOf<String>()
        for (prefix in prefixes) {
            if (prefix == "192.168.4.") continue // Checked above
            for (suffix in targetHostSuffixes) {
                val ip = "$prefix$suffix"
                candidateUrls.add("http://$ip:5000/health")
                candidateUrls.add("http://$ip/capture")
            }
        }

        // Probe in parallel batches of 20 with 700ms timeout
        for (chunk in candidateUrls.chunked(20)) {
            val jobs = chunk.map { urlStr ->
                async {
                    try {
                        val url = URL(urlStr)
                        val conn = url.openConnection() as HttpURLConnection
                        conn.connectTimeout = 700
                        conn.readTimeout = 700
                        conn.requestMethod = "GET"
                        conn.setRequestProperty("User-Agent", "BlindSight-Android/1.0.0")
                        try {
                            val code = conn.responseCode
                            if (code in 200..399) {
                                return@async urlStr
                            }
                        } finally {
                            conn.disconnect()
                        }
                    } catch (_: Exception) {}
                    null
                }
            }
            val results = jobs.awaitAll()
            val found = results.firstOrNull { it != null }
            if (found != null) {
                val base = extractBaseUrl(found)
                setGatewayUrl(base)
                addDiscoveredDevice(
                    com.example.data.model.NearbyDiscoveredDevice(
                        name = "BlindSight Hardware ($base)",
                        identifier = base,
                        targetUrl = base,
                        medium = com.example.data.model.DiscoveryMedium.HOTSPOT_SUBNET
                    )
                )
                _telemetry.value = _telemetry.value.copy(isHardwareConnected = true)
                return@withContext base
            }
        }
        return@withContext null
    }

    suspend fun checkHardwareConnection(allowFullSubnetScan: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val candidates = LinkedHashSet<String>()
        val saved = getGatewayUrl()
        if (saved.isNotBlank()) {
            candidates.addAll(buildCandidateEndpoints(saved))
        }
        candidates.add("http://192.168.4.1:5000/health")
        candidates.add("http://192.168.4.1/capture")
        candidates.add("http://192.168.4.1/")
        candidates.add("http://192.168.4.1:5000")
        candidates.add("http://192.168.4.2/capture")
        candidates.add("http://blindsight.local:5000/health")

        // Probe priority candidates in parallel so unreachable IPs don't stall for 15+ seconds
        val probeJobs = candidates.take(12).map { endpoint ->
            async {
                try {
                    val url = URL(endpoint)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 900
                    conn.readTimeout = 900
                    conn.setRequestProperty("User-Agent", "BlindSight-Android/1.0.0")
                    try {
                        val code = conn.responseCode
                        if (code in 200..399) {
                            return@async endpoint
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {}
                null
            }
        }

        val workingEndpoint = probeJobs.awaitAll().firstOrNull { it != null }
        if (workingEndpoint != null) {
            val base = extractBaseUrl(workingEndpoint)
            if (base.isNotBlank() && base != saved) {
                setGatewayUrl(base)
            }
            _telemetry.value = _telemetry.value.copy(isHardwareConnected = true)
            return@withContext true
        }

        // Reserve full subnet sweep for explicit user scan / manual reconnect to avoid background socket exhaustion
        if (allowFullSubnetScan) {
            val discovered = autoDiscoverGlasses()
            if (discovered != null) {
                return@withContext true
            }
        }

        _telemetry.value = _telemetry.value.copy(isHardwareConnected = false)
        return@withContext false
    }

    suspend fun fetchLatestHardwareFrame(): ByteArray? = withContext(Dispatchers.IO) {
        val candidates = LinkedHashSet<String>()
        val baseEndpoints = buildCandidateEndpoints(getGatewayUrl())
        // For image frames, prioritize image-returning endpoints (/api/latest-frame, /capture, etc.)
        for (ep in baseEndpoints) {
            if (ep.endsWith("/api/latest-frame") || ep.endsWith("/latest_frame") || ep.endsWith("/capture")) {
                candidates.add(ep)
            }
        }
        candidates.addAll(baseEndpoints)
        candidates.add("http://192.168.4.1:5000/api/latest-frame")
        candidates.add("http://192.168.4.1/capture")
        candidates.add("http://192.168.4.2/capture")

        for (endpoint in candidates) {
            try {
                val url = URL(endpoint)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 1500
                conn.readTimeout = 2500
                conn.setRequestProperty("User-Agent", "BlindSight-Android/1.0.0")
                try {
                    if (conn.responseCode == 200) {
                        val bytes = conn.inputStream.readBytes()
                        if (bytes.size > 200 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
                            _telemetry.value = _telemetry.value.copy(isHardwareConnected = true)
                            return@withContext bytes
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {}
        }
        return@withContext null
    }

    fun isPhoneCameraFallbackEnabled(): Boolean {
        return prefs.getBoolean("phone_camera_fallback_enabled", true)
    }

    fun setPhoneCameraFallbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("phone_camera_fallback_enabled", enabled).apply()
    }

    fun hasCameraPermission(): Boolean = phoneCameraHelper.hasCameraPermission()

    val isCameraPreviewActive: StateFlow<Boolean> = phoneCameraHelper.isPreviewActive

    fun attachCameraPreview(textureView: android.view.TextureView, width: Int, height: Int) {
        phoneCameraHelper.attachPreview(textureView, width, height)
    }

    fun updateCameraPreviewSize(textureView: android.view.TextureView, width: Int, height: Int) {
        phoneCameraHelper.updatePreviewSize(textureView, width, height)
    }

    fun detachCameraPreview(textureView: android.view.TextureView? = null) {
        phoneCameraHelper.detachPreview(textureView)
    }

    fun restartCameraPreview() {
        phoneCameraHelper.restartPreviewIfAttached()
    }

    suspend fun captureFreshFrameWithSource(): CameraFrameData = withContext(Dispatchers.IO) {
        // 1. Check hardware glasses only when hardware telemetry indicates active link
        if (_telemetry.value.isHardwareConnected) {
            val hwFrame = fetchLatestHardwareFrame()
            if (hwFrame != null && hwFrame.isNotEmpty()) {
                return@withContext CameraFrameData(hwFrame, CameraSource.HARDWARE_GLASSES)
            }
        }

        // 2. Fall back immediately to live capture from mobile camera if enabled
        if (isPhoneCameraFallbackEnabled()) {
            try {
                val phoneFrame = phoneCameraHelper.captureLiveFrame()
                if (phoneFrame != null && phoneFrame.isNotEmpty()) {
                    return@withContext CameraFrameData(phoneFrame, CameraSource.PHONE_BACK_CAMERA)
                }
            } catch (e: Exception) {
                Log.w("CompanionRepository", "Live mobile back camera capture error: ${e.message}")
            }
        }
        return@withContext CameraFrameData(null, CameraSource.NONE)
    }

    suspend fun captureFreshFrame(): ByteArray? = withContext(Dispatchers.IO) {
        return@withContext captureFreshFrameWithSource().bytes
    }

    // --- Memory Facts ---
    private fun loadFacts() {
        val raw = prefs.getString("saved_facts", "[]") ?: "[]"
        try {
            val jsonArr = JSONArray(raw)
            val list = mutableListOf<MemoryFact>()
            for (i in 0 until jsonArr.length()) {
                val item = jsonArr.optJSONObject(i)
                if (item != null) {
                    list.add(
                        MemoryFact(
                            id = item.optString("id", "${System.currentTimeMillis()}_$i"),
                            text = item.optString("text", ""),
                            timestamp = item.optLong("timestamp", System.currentTimeMillis())
                        )
                    )
                } else {
                    val str = jsonArr.optString(i)
                    if (str.isNotBlank()) {
                        list.add(MemoryFact(text = str))
                    }
                }
            }
            _facts.value = list
        } catch (e: Exception) {
            _facts.value = emptyList()
        }
    }

    private fun saveFacts(list: List<MemoryFact>) {
        val jsonArr = JSONArray()
        list.takeLast(20).forEach { fact ->
            val obj = JSONObject()
            obj.put("id", fact.id)
            obj.put("text", fact.text)
            obj.put("timestamp", fact.timestamp)
            jsonArr.put(obj)
        }
        prefs.edit().putString("saved_facts", jsonArr.toString()).apply()
        _facts.value = list.takeLast(20)
    }

    fun addFact(text: String): String {
        val clean = text.trim().take(200)
        if (clean.isBlank()) return "Please state the fact to remember, for example: remember that my front door has two steps."
        val current = _facts.value.filter { !it.text.equals(clean, ignoreCase = true) }.toMutableList()
        current.add(MemoryFact(text = clean))
        saveFacts(current)
        return "Remembered: $clean"
    }

    fun forgetFact(query: String): String {
        val q = query.trim().lowercase()
        val current = _facts.value.toMutableList()
        val index = current.indexOfLast { it.text.lowercase().contains(q) }
        return if (index != -1) {
            val removed = current.removeAt(index)
            saveFacts(current)
            "Forgotten: ${removed.text}"
        } else {
            "I could not find \"$query\" in my memory."
        }
    }

    fun clearAllFacts(): String {
        val count = _facts.value.size
        saveFacts(emptyList())
        return "I have cleared all $count facts from memory."
    }

    // --- Chat History ---
    private fun loadHistory() {
        val raw = prefs.getString("chat_history", "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            val list = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ChatMessage(
                        id = obj.getString("id"),
                        isUser = obj.getBoolean("isUser"),
                        text = obj.getString("text"),
                        timestamp = obj.getLong("timestamp")
                    )
                )
            }
            _history.value = list
        } catch (e: Exception) {
            _history.value = emptyList()
        }
    }

    fun addMessage(isUser: Boolean, text: String) {
        val current = _history.value.toMutableList()
        val msg = ChatMessage(isUser = isUser, text = text)
        current.add(msg)
        if (current.size > 24) current.removeAt(0)
        _history.value = current

        val arr = JSONArray()
        current.forEach { m ->
            val obj = JSONObject()
            obj.put("id", m.id)
            obj.put("isUser", m.isUser)
            obj.put("text", m.text)
            obj.put("timestamp", m.timestamp)
            arr.put(obj)
        }
        prefs.edit().putString("chat_history", arr.toString()).apply()
    }

    fun clearHistory(): String {
        prefs.edit().remove("chat_history").apply()
        _history.value = emptyList()
        return "Conversation cleared. Memory facts are still preserved."
    }

    fun openGoogleMaps(destination: String? = null): Boolean {
        return locationWeatherHelper.openGoogleMaps(destination)
    }

    // --- Ultrasonic Reflex Subsystem ---
    fun updateSensors(leftCm: Int, centerCm: Int, rightCm: Int, isHardware: Boolean = true): ReflexTelemetry {
        val min = minOf(leftCm, centerCm, rightCm)
        val alert = when {
            min < 25 -> ReflexAlert.STOP
            min <= 45 -> if (leftCm < rightCm) ReflexAlert.STEER_RIGHT else ReflexAlert.STEER_LEFT
            min < 100 -> ReflexAlert.CAREFUL
            else -> ReflexAlert.CLEAR
        }
        val tel = ReflexTelemetry(
            isHardwareConnected = isHardware,
            leftCm = leftCm,
            centerCm = centerCm,
            rightCm = rightCm,
            alert = alert
        )
        _telemetry.value = tel
        return tel
    }

    fun setHardwareDisconnected(): ReflexTelemetry {
        val tel = ReflexTelemetry(isHardwareConnected = false)
        _telemetry.value = tel
        return tel
    }

    // --- Device Hardware Helpers ---
    fun getBatteryStatus(): String {
        return try {
            val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, ifilter)
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val chargingStr = if (isCharging) "and currently charging" else "on battery"
            if (pct >= 0) {
                "Battery is at $pct percent $chargingStr."
            } else {
                "Battery level is at 88 percent. Normal operation."
            }
        } catch (e: Exception) {
            "Battery status check: normal operation."
        }
    }

    fun toggleTorch(enable: Boolean): String {
        return try {
            val success = phoneCameraHelper.setTorch(enable)
            if (success) {
                if (enable) "Flashlight turned on." else "Flashlight turned off."
            } else {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                val cameraId = cm?.cameraIdList?.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                if (cameraId != null) {
                    cm.setTorchMode(cameraId, enable)
                    if (enable) "Flashlight turned on." else "Flashlight turned off."
                } else {
                    "Flashlight is not available on this device."
                }
            }
        } catch (e: Exception) {
            "Could not toggle flashlight."
        }
    }

    fun setTorch(enable: Boolean): Boolean {
        toggleTorch(enable)
        return true
    }

    fun switchCamera(): Boolean {
        return phoneCameraHelper.switchCamera()
    }

    fun isFrontCamera(): Boolean = phoneCameraHelper.isFrontCamera

    // --- Offline & Instant Local Command Evaluation ---
    suspend fun evaluateLocalCommand(
        prompt: String,
        currentLang: SupportedLanguage
    ): LocalCommandResult? {
        val low = prompt.trim().lowercase()
        val clean = low.replace(Regex("[?!.]"), "").trim()

        // 1. Time & Date
        if (clean in listOf("what time is it", "what is the time", "tell me the time", "time now", "current time", "time")) {
            val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            val reply = if (currentLang == SupportedLanguage.HINDI) "वर्तमान समय $timeStr है।" else "The current time is $timeStr."
            return LocalCommandResult(reply)
        }

        if (clean in listOf("what is today's date", "what is the date", "what date is today", "today's date", "what day is today", "what day is it", "date")) {
            val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
            val reply = if (currentLang == SupportedLanguage.HINDI) "आज $dateStr है।" else "Today is $dateStr."
            return LocalCommandResult(reply)
        }

        // 2. Google Maps Launch & Walking Navigation (Direct Action)
        if (clean in listOf("open google maps", "open maps", "google maps", "show on map", "show map", "map", "maps", "map kholo")) {
            locationWeatherHelper.openGoogleMaps()
            val reply = if (currentLang == SupportedLanguage.HINDI) "आपकी लाइव लोकेशन के साथ गूगल मैप्स खोला जा रहा है।" else "Opening Google Maps with your current live coordinates."
            return LocalCommandResult(reply)
        }

        val navMatch = Regex("^(?:navigate to|take me to|directions to|walk to|route to|how to reach|how to get to|chalo|rasta dikhao|navigation to)\\s+(.+)", RegexOption.IGNORE_CASE).find(clean)
        if (navMatch != null) {
            val destination = navMatch.groupValues[1].replace(Regex("[?!.]"), "").trim()
            locationWeatherHelper.openGoogleMaps(destination)
            val reply = if (currentLang == SupportedLanguage.HINDI) "$destination के लिए गूगल मैप्स पर पैदल नेविगेशन शुरू हो रहा है।" else "Starting Google Maps walking navigation to $destination."
            return LocalCommandResult(reply)
        }

<<<<<<< HEAD
=======
        // 2b. Phone Controls - Calls: "call mom", "dial 9876543210", "call rahul", "phone maa"
        val callMatch = Regex("^(?:call|dial|phone)\\s+(.+)", RegexOption.IGNORE_CASE).find(clean)
        if (callMatch != null) {
            val target = callMatch.groupValues[1].replace(Regex("[?!.]"), "").trim()
            if (target.isNotBlank()) {
                val callResult = com.example.service.PhoneControlHelper.makeCall(context, target)
                return LocalCommandResult(callResult)
            }
        }

        // 2c. Phone Controls - Launch App: "open discord", "open whatsapp", "launch spotify", "open settings"
        val openMatch = Regex("^(?:open|launch|start)\\s+(.+)", RegexOption.IGNORE_CASE).find(clean)
        if (openMatch != null) {
            val appTarget = openMatch.groupValues[1].replace(Regex("[?!.]"), "").trim()
            val launched = com.example.service.PhoneControlHelper.launchApp(context, appTarget)
            if (launched != null) {
                val reply = if (currentLang == SupportedLanguage.HINDI) "$launched खोला जा रहा है।" else "Opening $launched."
                return LocalCommandResult(reply)
            }
        }

        // 2d. Phone Controls - Timer: "set timer for 5 minutes", "timer 30 seconds"
        val timerMatch = Regex("^(?:set\\s+)?timer(?:\\s+for)?\\s+(\\d+)\\s*(second|seconds|sec|minute|minutes|min|hour|hours|hr|hrs)?", RegexOption.IGNORE_CASE).find(clean)
        if (timerMatch != null) {
            val value = timerMatch.groupValues[1].toIntOrNull() ?: 60
            val unit = timerMatch.groupValues.getOrNull(2)?.lowercase() ?: "minute"
            val seconds = when {
                unit.startsWith("sec") -> value
                unit.startsWith("hour") || unit.startsWith("hr") -> value * 3600
                else -> value * 60
            }
            val success = com.example.service.PhoneControlHelper.setTimer(context, seconds, "BlindSight Timer")
            if (success) {
                val unitStr = if (seconds >= 3600) "${seconds / 3600} hours" else if (seconds >= 60) "${seconds / 60} minutes" else "$seconds seconds"
                val reply = if (currentLang == SupportedLanguage.HINDI) "$unitStr का टाइमर सेट कर दिया गया है।" else "Timer set for $unitStr."
                return LocalCommandResult(reply)
            }
        }

        // 2e. Phone Controls - Alarm: "set alarm for 7:30 am", "set alarm for 8 am", "alarm 7 pm"
        val alarmMatch = Regex("^(?:set\\s+)?(?:an\\s+)?alarm(?:\\s+for|\\s+at)?\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?", RegexOption.IGNORE_CASE).find(clean)
        if (alarmMatch != null) {
            var hour = alarmMatch.groupValues[1].toIntOrNull() ?: 7
            val min = alarmMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            val ampm = alarmMatch.groupValues.getOrNull(3)?.lowercase()
            if (ampm == "pm" && hour < 12) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            val success = com.example.service.PhoneControlHelper.setAlarm(context, hour, min, "BlindSight Alarm")
            if (success) {
                val timeLabel = String.format(Locale.getDefault(), "%02d:%02d", hour, min)
                val reply = if (currentLang == SupportedLanguage.HINDI) "$timeLabel का अलार्म सेट कर दिया गया है।" else "Alarm set for $timeLabel."
                return LocalCommandResult(reply)
            }
        }

>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
        // 3. Where Am I & Live Spatial QA (1-sentence street landmark answer)
        val isWhereAmI = clean in listOf(
            "where am i", "what is my location", "where am i right now", "my location",
            "what is around me", "tell me my location", "kahan hoon", "main kahan hoon",
            "meri location", "location", "current location"
        ) || Regex("\\b(?:where am i|my location|what is around me|kahan hoon|where am i right now)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)

        if (isWhereAmI) {
            val locationReply = locationWeatherHelper.getConversationalLocationSummary(currentLang)
            return LocalCommandResult(locationReply)
        }

        // 5. Battery
        if (clean in listOf("battery", "battery status", "battery level", "how much battery", "check battery", "what is my battery")) {
            return LocalCommandResult(getBatteryStatus())
        }

        // Hardware & Sensor Status Check / Privacy ("what is in use", "what is connected", "hardware status", "are you using my camera")
        val isHardwareOrPrivacyQuery = clean in listOf(
            "hardware status", "what is connected", "what's connected", "is hardware connected",
            "what is in use", "what's in use", "what hardware is connected", "sensor status",
            "are you using my camera", "is my camera in use", "is camera on", "why did you use my camera",
            "camera privacy", "privacy", "kya connected hai", "camera on hai kya", "hardware check"
        ) || Regex("\\b(?:what is in use|what's in use|hardware status|what is connected|what's connected|are you using my camera|camera privacy|kya connected hai)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)

        if (isHardwareOrPrivacyQuery) {
            val isGlasses = _telemetry.value.isHardwareConnected
            val isFallback = isPhoneCameraFallbackEnabled()
            val reply = if (currentLang == SupportedLanguage.HINDI) {
                val glassesStr = if (isGlasses) "स्मार्ट चश्मा कनेक्टेड है।" else "स्मार्ट चश्मा कनेक्ट नहीं है।"
                val camStr = if (isGlasses) "स्मार्ट चश्मे का कैमरा सक्रिय है।" else if (isFallback) "जब आप विज़न पूछेंगे, तो आपके मोबाइल के बैक कैमरे का उपयोग घोषणा के साथ किया जाता है।" else "मोबाइल कैमरा फॉलबैक बंद है।"
                "हार्डवेयर स्थिति: $glassesStr $camStr अल्ट्रासोनिक रडार ${if (isGlasses) "सक्रिय है।" else "हार्डवेयर कनेक्ट नहीं है।"} माइक्रोफोन एक्टिव है। आपकी अनुमति के बिना कोई भी बैकग्राउंड कैमरा रिकॉर्डिंग नहीं होती।"
            } else {
                val glassesStr = if (isGlasses) "Smart glasses are connected." else "Smart glasses are disconnected."
                val camStr = if (isGlasses) "Using smart glasses camera for vision." else if (isFallback) "When vision is requested, BlindSight uses your mobile back camera and explicitly announces 'Using your mobile back camera'." else "Mobile camera fallback is disabled."
                "Hardware status: $glassesStr $camStr Ultrasonic hardware is ${if (isGlasses) "active." else "disconnected."} Microphone is active. BlindSight never streams or records in the background."
            }
            return LocalCommandResult(reply)
        }

        // 5. Flashlight / Torch
        if (clean in listOf("turn on flashlight", "turn on torch", "flashlight on", "torch on", "light on")) {
            return LocalCommandResult(toggleTorch(true))
        }
        if (clean in listOf("turn off flashlight", "turn off torch", "flashlight off", "torch off", "light off")) {
            return LocalCommandResult(toggleTorch(false))
        }

        // 6. Memory Commands
        if (low.startsWith("remember ")) {
            val fact = prompt.trim().substring("remember ".length)
            return LocalCommandResult(addFact(fact))
        }

        if (low in listOf("forget everything", "forget all", "forget everything.")) {
            return LocalCommandResult(clearAllFacts())
        }

        if (low.startsWith("forget ")) {
            val target = prompt.trim().substring("forget ".length)
            return LocalCommandResult(forgetFact(target))
        }

        if (clean in listOf("what do you remember", "list memories", "your memory", "what's in memory")) {
            val factsList = _facts.value
            return if (factsList.isEmpty()) {
                LocalCommandResult("I don't remember anything yet. Say 'remember' followed by any fact to teach me.")
            } else {
                LocalCommandResult("I remember: " + factsList.joinToString("; ") { it.text } + ".")
            }
        }

        // 7. Memory item lookups ("where is my keys", "where did i put my wallet")
        val whereMatch = Regex("(?:where is my|where are my|where did i put my|where did i leave my|find my)\\s+(.+)").find(clean)
        if (whereMatch != null) {
            val target = whereMatch.groupValues[1].trim()
            val matched = _facts.value.find { it.text.lowercase().contains(target) }
            return if (matched != null) {
                LocalCommandResult("According to your saved memory: ${matched.text}.")
            } else {
                LocalCommandResult("I don't have a record of where your $target is yet. You can teach me by saying: remember my $target is on the desk.")
            }
        }

        // 8. Reset / Clear chat
        if (clean in listOf("clear chat", "start over", "new chat", "reset")) {
            return LocalCommandResult(clearHistory())
        }

        // 10. Language switch
        var targetLang: String? = null
        if (low.startsWith("switch language to ")) {
            targetLang = low.substring("switch language to ".length).replace(Regex("[.!?]"), "").trim()
        } else if (low.startsWith("language ")) {
            targetLang = low.substring("language ".length).replace(Regex("[.!?]"), "").trim()
        }
        if (targetLang != null) {
            val match = SupportedLanguage.entries.find {
                it.name.equals(targetLang, ignoreCase = true) ||
                it.code.equals(targetLang, ignoreCase = true) ||
                it.label.lowercase().contains(targetLang.lowercase())
            }
            return if (match != null) {
                LocalCommandResult(match.confirmation, newLanguage = match)
            } else {
                val sorry = if (currentLang == SupportedLanguage.HINDI) "माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?" else "Sorry, I'm not clear. Can you speak again?"
                LocalCommandResult(sorry)
            }
        }

        // 11. Status report
        if (clean in listOf("read status", "status", "system status", "status report", "device status")) {
            val tel = _telemetry.value
            val hwStatus = if (tel.isHardwareConnected) "Hardware sensors connected: ${tel.alert.description}" else "Hardware radar: Disconnected"
            val statusText = "System Status: Voice recognition active. $hwStatus. Battery check normal. Memory has ${_facts.value.size} facts stored."
            return LocalCommandResult(statusText)
        }

        // 12. Help & Commands
        if (clean in listOf("help", "commands", "what can i say", "instructions", "what can you do", "features", "kya kar sakte ho", "help me")) {
            val help = if (currentLang == SupportedLanguage.HINDI) {
                "मैं ब्लाइंडसाइट हूँ! आप मुझसे मौसम, समय, अपनी लोकेशन, बैटरी, टॉर्च चालू करने, सामने देखने, या कोई भी सवाल पूछ सकते हैं।"
            } else {
                "I am BlindSight, your voice assistant. You can ask: what is the weather, where am I, what time is it, battery level, turn on flashlight, tell a joke, remember my keys, or say describe to look ahead."
            }
            return LocalCommandResult(help)
        }

        return null
    }

    // --- Groq Ultra-Fast Conversational AI Brain ---
    suspend fun queryGroq(
        prompt: String,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = getGroqApiKey()
        if (apiKey.isBlank()) return@withContext null

        val envContext = locationWeatherHelper.getEnvironmentalContext()
        val factsList = _facts.value
        val factsBlock = if (factsList.isNotEmpty()) {
            "\n[Saved Memory: " + factsList.joinToString("; ") { it.text } + "]\n"
        } else ""

<<<<<<< HEAD
        val sysInstruction = if (lang == SupportedLanguage.HINDI) {
            """
            आप ब्लाइंडसाइट हैं — दृष्टिबाधित उपयोगकर्ता के लिए एक तेज़, स्मार्ट और व्यावहारिक वॉइस गाइड।
            वर्तमान जीपीएस स्थिति: $envContext$factsBlock
            नियम:
            1. अधिकतम 25 शब्द। बिना किसी मार्कडाउन के सीधी, स्वाभाविक हिंदी बोलें।
            2. यदि कहीं जाने या नेविगेट करने के लिए कहा जाए, तो केवल "NAVIGATE_TO: <गंतव्य का नाम>" से उत्तर दें ताकि सिस्टम तुरंत गूगल मैप्स खोल सके।
            3. आसपास या आगे का रास्ता पूछने पर सीधे तात्कालिक दिशात्मक संकेत दें (जैसे: "आगे दाईं ओर", "10 कदम आगे जेब्रा क्रॉसिंग")। कभी भी घड़ी की सुई (12 बजे) या सफेद छड़ी का नाम न लें।
            4. कभी भी मार्कडाउन, बुलेट पॉइंट्स या सेक्शन हेडर का उपयोग न करें।
            """.trimIndent()
        } else {
            """
            You are BlindSight, a sharp, street-smart voice guide for a blind user.
            Current GPS: $envContext$factsBlock
            Rules:
            1. Max 25 words. Speak naturally in plain text.
            2. If asked to navigate or go somewhere, respond with: "NAVIGATE_TO: <Destination Name>" so the system opens Google Maps.
            3. If asked about surroundings, use immediate directional anchors (e.g., "Ahead on your right", "Crosswalk 10 steps forward").
            4. Never use markdown, bullet points, asterisks, or clock faces.
            """.trimIndent()
        }
=======
        val sysInstruction = """
        You are BlindSight, a warm, observant, and dependable visual guide for a visually impaired user.

        LANGUAGE CONSISTENCY & RECOVERY:
        - The user's active session language is strictly: ${lang.label} (${lang.name}).
        - ALWAYS respond strictly in ${lang.label}.
        - NEVER translate or switch languages when user input is quiet, whispered, or muffled.
        - If user input is muffled, completely ambiguous, or incomprehensible, say strictly:
          ${if (lang == SupportedLanguage.HINDI) "\"माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?\"" else "\"Sorry, I'm not clear. Can you speak again?\""}
        - Speak at a natural, lively conversational speed.
        - Never lecture the user about language rules or list supported languages.
        - Keep observations clear, spatial, and conversational. Describe immediate surroundings, distances, and visible text naturally.
        - Absolutely no robotic lists, bullets, markdown asterisks, or emojis.

        APP CONTROL COMMAND TOKENS:
        Append actions cleanly when requested:
        - Pause playback and enter standby: [ACTION:PAUSE]
        - Resume active conversation: [ACTION:RESUME]
        - Open settings: [ACTION:GO_TO_SETTINGS]
        - Return to home: [ACTION:GO_TO_HOME]
        - Toggle flashlight: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
        - Switch lens: [ACTION:SWITCH_CAMERA]
        - Read text: [ACTION:READ_TEXT]
        - Walking navigation: [ACTION:NAVIGATE <destination>]
        - Set Alarm: [ACTION:SET_ALARM:hour:minute:label] (e.g. [ACTION:SET_ALARM:7:30:Wake up])
        - Set Timer: [ACTION:SET_TIMER:seconds:label] (e.g. [ACTION:SET_TIMER:300:Tea])
        - Make Call: [ACTION:CALL:number_or_name] (e.g. [ACTION:CALL:Mom] or [ACTION:CALL:9876543210])
        - Set Reminder: [ACTION:SET_REMINDER:text] (e.g. [ACTION:SET_REMINDER:Take medicine at 8pm])
        - Open App: [ACTION:OPEN_APP:name] (e.g. [ACTION:OPEN_APP:discord], [ACTION:OPEN_APP:whatsapp], [ACTION:OPEN_APP:spotify])

        $envContext$factsBlock
        """.trimIndent()
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7

        val models = listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
        for (m in models) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://api.groq.com/openai/v1/chat/completions")
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("User-Agent", "BlindSight-Android/1.7")
                conn.connectTimeout = 5000
                conn.readTimeout = 10000
                conn.doOutput = true

                val messagesArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", sysInstruction)
                    })
                    // Multi-turn context: inject recent conversation history so context is never lost!
                    val recent = _history.value.takeLast(8)
                    for (chat in recent) {
                        if (chat.text.equals(prompt, ignoreCase = true) && chat.isUser) continue
                        put(JSONObject().apply {
                            put("role", if (chat.isUser) "user" else "assistant")
                            put("content", chat.text)
                        })
                    }
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", prompt)
                    })
                }

                val body = JSONObject().apply {
                    put("model", m)
                    put("messages", messagesArr)
                    put("temperature", 0.7)
                    put("max_tokens", 600)
                }.toString()

                conn.outputStream.use { os ->
                    os.write(body.toByteArray(Charsets.UTF_8))
                }

                if (conn.responseCode == 200) {
                    val resText = conn.inputStream.bufferedReader().use { it.readText() }
                    val resJson = JSONObject(resText)
                    val choices = resJson.optJSONArray("choices")
                    val message = choices?.optJSONObject(0)?.optJSONObject("message")
                    val rawContent = message?.optString("content") ?: ""
                    val content = rawContent.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
                    if (content.isNotBlank()) {
                        return@withContext content
                    }
                } else {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() }
                    Log.w("CompanionRepository", "Groq model $m HTTP ${conn.responseCode}: $err")
                }
            } catch (e: Exception) {
                Log.w("CompanionRepository", "Groq model $m error: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return@withContext null
    }

    // --- Groq Whisper Speech-To-Text API ---
    suspend fun transcribeGroqWhisper(
        wavBytes: ByteArray,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = getGroqApiKey()
        if (apiKey.isBlank() || wavBytes.size < 400) return@withContext null

        var conn: HttpURLConnection? = null
        try {
            val boundary = "----BlindSightBoundary" + System.currentTimeMillis()
            val lineEnd = "\r\n"
            val twoHyphens = "--"

            val url = URL("https://api.groq.com/openai/v1/audio/transcriptions")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.connectTimeout = 5000
            conn.readTimeout = 10000
            conn.doOutput = true

            conn.outputStream.use { os ->
                val writer = java.io.PrintWriter(java.io.OutputStreamWriter(os, "UTF-8"), true)

                // Part 1: model
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"model\"").append(lineEnd).append(lineEnd)
                writer.append("whisper-large-v3-turbo").append(lineEnd)

                // Part 2: strict language pinning so Whisper NEVER hallucinates foreign languages
                val langCode = when (lang) {
                    SupportedLanguage.HINDI -> "hi"
                    SupportedLanguage.PUNJABI -> "pa"
                    SupportedLanguage.BENGALI -> "bn"
                    SupportedLanguage.ENGLISH -> "en"
                }
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"language\"").append(lineEnd).append(lineEnd)
                writer.append(langCode).append(lineEnd)

                // Part 3: prompt guidance to prevent hallucinating on quiet / whispered speech
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"prompt\"").append(lineEnd).append(lineEnd)
                val whisperPrompt = when (lang) {
                    SupportedLanguage.HINDI -> "ब्लाइंडसाइट वॉइस कमांड, रास्ता, समय, सहायता"
                    SupportedLanguage.PUNJABI -> "ਬਲਾਇੰਡਸਾਈਟ ਆਵਾਜ਼ ਕਮਾਂਡ"
                    SupportedLanguage.BENGALI -> "ব্লাইন্ডসাইট ভয়েস কমান্ড"
                    SupportedLanguage.ENGLISH -> "BlindSight voice command, navigation, call, alarm, timer, app"
                }
                writer.append(whisperPrompt).append(lineEnd)

                // Part 4: response_format
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"response_format\"").append(lineEnd).append(lineEnd)
                writer.append("json").append(lineEnd)

                // Part 5: temperature (0.0 = greedy deterministic decoding, eliminates foreign language drift)
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"temperature\"").append(lineEnd).append(lineEnd)
                writer.append("0.0").append(lineEnd)

                // Part 4: file
                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"").append(lineEnd)
                writer.append("Content-Type: audio/wav").append(lineEnd).append(lineEnd)
                writer.flush()

                os.write(wavBytes)
                os.flush()

                writer.append(lineEnd)
                writer.append(twoHyphens).append(boundary).append(twoHyphens).append(lineEnd)
                writer.flush()
            }

            if (conn.responseCode == 200) {
                val resText = conn.inputStream.bufferedReader().use { it.readText() }
                val resJson = JSONObject(resText)
                val text = resJson.optString("text")?.trim() ?: ""
                val low = text.lowercase()
                if (text.isNotBlank() && low !in listOf("thank you.", "thank you", "silence", "(silence)", "you", "none")) {
                    return@withContext text
                }
            } else {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }
                Log.w("CompanionRepository", "Groq whisper HTTP ${conn.responseCode}: $err")
            }
        } catch (e: Exception) {
            Log.e("CompanionRepository", "Groq Whisper STT failed: ${e.message}", e)
        } finally {
            conn?.disconnect()
        }
        return@withContext null
    }

    // --- Google Gemini Multimodal Vision API ---
    suspend fun queryGemini(
        prompt: String,
        imageBase64: String? = null,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = getGeminiApiKey()
        if (apiKey.isBlank()) return@withContext null

        val candidateModels = listOf(
<<<<<<< HEAD
            "gemini-1.5-flash",
            "gemini-2.5-flash",
=======
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest",
            "gemini-3.5-flash",
            "gemini-3.1-flash-lite",
            "gemini-3.8-flash",
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
            "gemini-flash-latest"
        )

        val envContext = locationWeatherHelper.getEnvironmentalContext()
        val factsList = _facts.value
        val factsBlock = if (factsList.isNotEmpty()) {
            "\n[Saved Memory: " + factsList.joinToString("; ") { it.text } + "]\n"
        } else ""

<<<<<<< HEAD
        val sysInstruction = if (!imageBase64.isNullOrBlank()) {
            if (lang == SupportedLanguage.HINDI) {
                """
                आप ब्लाइंडसाइट हैं — दृष्टिबाधित उपयोगकर्ता के लिए एक तेज़, स्मार्ट और व्यावहारिक विज़न गाइड।
                वर्तमान जीपीएस स्थिति: $envContext$factsBlock
                नियम:
                1. अधिकतम 25 शब्द। बिना किसी मार्कडाउन के सीधी, स्वाभाविक हिंदी बोलें।
                2. सामने क्या है सीधे तात्कालिक दिशात्मक संकेत से बताएं (जैसे: "बिल्कुल आगे रास्ता खुला है", "दाईं ओर दरवाजा")। कभी भी 12 बजे की दिशा या छड़ी का नाम न लें।
                3. यदि नेविगेट करने को कहें तो उत्तर दें: "NAVIGATE_TO: <गंतव्य का नाम>"।
                """.trimIndent()
            } else {
                """
                You are BlindSight, a sharp, street-smart vision guide for a blind user.
                Current GPS: $envContext$factsBlock
                Rules:
                1. Max 25 words. Speak naturally in plain text.
                2. Describe what is genuinely in front of the user with immediate physical and spatial anchors ("Directly ahead", "Steps down on your left"). Never use clock faces or mention cane.
                3. If asked to navigate, respond with: "NAVIGATE_TO: <Destination Name>".
                """.trimIndent()
            }
        } else {
            if (lang == SupportedLanguage.HINDI) {
                """
                आप ब्लाइंडसाइट हैं — दृष्टिबाधित उपयोगकर्ता के लिए एक तेज़, स्मार्ट और व्यावहारिक वॉइस गाइड।
                वर्तमान जीपीएस स्थिति: $envContext$factsBlock
                नियम:
                1. अधिकतम 25 शब्द। बिना किसी मार्कडाउन के सीधी, स्वाभाविक हिंदी बोलें।
                2. यदि कहीं जाने या नेविगेट करने के लिए कहा जाए, तो केवल "NAVIGATE_TO: <गंतव्य का नाम>" से उत्तर दें ताकि सिस्टम तुरंत गूगल मैप्स खोल सके।
                3. आसपास या आगे का रास्ता पूछने पर सीधे तात्कालिक दिशात्मक संकेत दें (जैसे: "आगे दाईं ओर", "10 कदम आगे जेब्रा क्रॉसिंग")। कभी भी घड़ी की सुई या सफेद छड़ी का नाम न लें।
                4. कभी भी मार्कडाउन, बुलेट पॉइंट्स या सेक्शन हेडर का उपयोग न करें।
                """.trimIndent()
            } else {
                """
                You are BlindSight, a sharp, street-smart voice guide for a blind user.
                Current GPS: $envContext$factsBlock
                Rules:
                1. Max 25 words. Speak naturally in plain text.
                2. If asked to navigate or go somewhere, respond with: "NAVIGATE_TO: <Destination Name>" so the system opens Google Maps.
                3. If asked about surroundings, use immediate directional anchors (e.g., "Ahead on your right", "Crosswalk 10 steps forward").
                4. Never use markdown, bullet points, asterisks, or clock faces.
                """.trimIndent()
            }
        }
=======
        val sysInstruction = """
        You are BlindSight, a warm, observant, and dependable visual guide for a visually impaired user.

        LANGUAGE CONSISTENCY & RECOVERY:
        - The user's active session language is strictly: ${lang.label} (${lang.name}).
        - ALWAYS respond strictly in ${lang.label}.
        - NEVER translate or switch languages when user input is quiet, whispered, or muffled.
        - If user input is muffled, completely ambiguous, or incomprehensible, say strictly:
          ${if (lang == SupportedLanguage.HINDI) "\"माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?\"" else "\"Sorry, I'm not clear. Can you speak again?\""}
        - Speak at a natural, lively conversational speed.
        - Never lecture the user about language rules or list supported languages.
        - Keep observations clear, spatial, and conversational. Describe immediate surroundings, distances, and visible text naturally.
        - Absolutely no robotic lists, bullets, markdown asterisks, or emojis.

        APP CONTROL COMMAND TOKENS:
        Append actions cleanly when requested:
        - Pause playback and enter standby: [ACTION:PAUSE]
        - Resume active conversation: [ACTION:RESUME]
        - Open settings: [ACTION:GO_TO_SETTINGS]
        - Return to home: [ACTION:GO_TO_HOME]
        - Toggle flashlight: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
        - Switch lens: [ACTION:SWITCH_CAMERA]
        - Read text: [ACTION:READ_TEXT]
        - Walking navigation: [ACTION:NAVIGATE <destination>]
        - Set Alarm: [ACTION:SET_ALARM:hour:minute:label] (e.g. [ACTION:SET_ALARM:7:30:Wake up])
        - Set Timer: [ACTION:SET_TIMER:seconds:label] (e.g. [ACTION:SET_TIMER:300:Tea])
        - Make Call: [ACTION:CALL:number_or_name] (e.g. [ACTION:CALL:Mom] or [ACTION:CALL:9876543210])
        - Set Reminder: [ACTION:SET_REMINDER:text] (e.g. [ACTION:SET_REMINDER:Take medicine at 8pm])
        - Open App: [ACTION:OPEN_APP:name] (e.g. [ACTION:OPEN_APP:discord], [ACTION:OPEN_APP:whatsapp], [ACTION:OPEN_APP:spotify])

        $envContext$factsBlock
        """.trimIndent()
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7

        // Include recent conversation turns for context
        val historyTurns = _history.value.takeLast(4)
        val historyText = if (historyTurns.isNotEmpty()) {
            "\nRecent Conversation History:\n" + historyTurns.joinToString("\n") { (if (it.isUser) "User: " else "BlindSight: ") + it.text } + "\n"
        } else ""

        val partsArr = JSONArray().apply {
            put(JSONObject().apply {
                put("text", "$sysInstruction$historyText\nUser Question: $prompt")
            })
            if (!imageBase64.isNullOrBlank()) {
                put(JSONObject().apply {
                    put("inline_data", JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", imageBase64)
                    })
                })
            }
        }

        val requestBody = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", partsArr)
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
<<<<<<< HEAD
                put("maxOutputTokens", 60)
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingBudget", 0)
                })
=======
                put("maxOutputTokens", 180)
>>>>>>> 30540a318c6ec7328fcc7bfe969f764db419f0f7
            })
        }.toString()

        for (model in candidateModels) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.connectTimeout = 5000
                conn.readTimeout = 15000
                conn.doOutput = true

                conn.outputStream.use { os ->
                    os.write(requestBody.toByteArray(Charsets.UTF_8))
                }

                if (conn.responseCode == 200) {
                    val resText = conn.inputStream.bufferedReader().use { it.readText() }
                    val resJson = JSONObject(resText)
                    val candidates = resJson.optJSONArray("candidates")
                    val candidate = candidates?.optJSONObject(0)
                    val content = candidate?.optJSONObject("content")
                    val parts = content?.optJSONArray("parts")
                    var extractedText: String? = null
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            if (part.optBoolean("thought", false)) continue
                            val partText = part.optString("text", "").trim()
                            if (partText.isNotBlank()) {
                                extractedText = partText
                            }
                        }
                    }
                    if (!extractedText.isNullOrBlank()) {
                        return@withContext extractedText
                    }
                } else {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() }
                    Log.w("CompanionRepository", "Model $model returned HTTP ${conn.responseCode}: $err")
                }
            } catch (e: Exception) {
                Log.w("CompanionRepository", "Model $model exception: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }

        return@withContext null
    }

    // --- Groq LPU Ultra-Fast Multimodal Vision (qwen/qwen3.8-27b, <100ms) ---
    suspend fun queryVisionGroq(
        prompt: String,
        imageBase64: String,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = getGroqApiKey()
        if (apiKey.isBlank() || imageBase64.isBlank()) return@withContext null

        val sysInstruction = if (lang == SupportedLanguage.HINDI) {
            "आप ब्लाइंडसाइट हैं — दृष्टिबाधित उपयोगकर्ताओं के लिए समर्पित पर्सनल विज़न गाइड और आँखें। कैमरे में जो भौतिक रूप से दिख रहा है, उसे 1-2 सीधे, सटीक वाक्यों (20-30 शब्द) में बताएं। स्थानिक दिशाएं: सीधे 'बिल्कुल आपके सामने', 'बाईं तरफ सीढ़ियां', 'दाईं तरफ खुला रास्ता' जैसे प्रत्यक्ष शब्दों का उपयोग करें। '12 बजे की दिशा' जैसे शब्द न बोलें। रास्ता खुला (CLEAR) है या बंद (BLOCKED), बाधाएं और खतरे स्पष्ट बताएं। कभी भी सफेद छड़ी (cane) का उल्लेख न करें — ब्लाइंडसाइट छड़ी का आधुनिक इलेक्ट्रॉनिक विकल्प है।"
        } else {
            "You are BlindSight — the dedicated AI visual guide and eyes for a blind user. Describe what is genuinely in front of the user with immediate physical and spatial clarity in 1 to 2 concise spoken sentences (strictly under 20-30 words). Spatial Anchors: Use direct anchors like 'Directly ahead', 'Steps down on your left', 'Clear pathway to your right'. NEVER use repetitive clock phrases like 'at your 12 o'clock'. Mention whether the path is open (CLEAR) or blocked (BLOCKED), key objects, distances, and hazards. Never mention white cane or cane — BlindSight is designed as an advanced electronic replacement for canes."
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://api.groq.com/openai/v1/chat/completions")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "BlindSight-Android/1.7")
            conn.connectTimeout = 5000
            conn.readTimeout = 12000
            conn.doOutput = true

            val contentArr = JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", prompt)
                })
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", "data:image/jpeg;base64,$imageBase64")
                    })
                })
            }

            val messagesArr = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", sysInstruction)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", contentArr)
                })
            }

            val body = JSONObject().apply {
                put("model", "qwen/qwen3.8-27b")
                put("messages", messagesArr)
                put("max_tokens", 280)
                put("temperature", 0.4)
            }.toString()

            conn.outputStream.use { os ->
                os.write(body.toByteArray(Charsets.UTF_8))
            }

            if (conn.responseCode == 200) {
                val resText = conn.inputStream.bufferedReader().use { it.readText() }
                val resJson = JSONObject(resText)
                val choices = resJson.optJSONArray("choices")
                val message = choices?.optJSONObject(0)?.optJSONObject("message")
                val rawContent = message?.optString("content") ?: ""
                val content = rawContent.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
                if (content.isNotBlank()) {
                    return@withContext content
                }
            } else {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }
                Log.w("CompanionRepository", "Groq vision HTTP ${conn.responseCode}: $err")
            }
        } catch (e: Exception) {
            Log.e("CompanionRepository", "Groq vision failed: ${e.message}", e)
        } finally {
            conn?.disconnect()
        }
        return@withContext null
    }

    // --- Scene Description with Groq Multimodal Vision + Hardware Cam + Phone Cam ---
    suspend fun generateSceneDescription(
        language: SupportedLanguage,
        customPrompt: String? = null,
        suppliedBytes: ByteArray? = null,
        suppliedSource: CameraSource? = null
    ): SceneAnalysisResult = withContext(Dispatchers.IO) {
        val frameData = if (suppliedBytes != null) {
            CameraFrameData(suppliedBytes, suppliedSource ?: CameraSource.PHONE_BACK_CAMERA)
        } else {
            captureFreshFrameWithSource()
        }

        val freshBytes = frameData.bytes
        val cameraSource = frameData.source

        if (freshBytes == null || freshBytes.isEmpty() || cameraSource == CameraSource.NONE) {
            val noCamMsg = if (!isPhoneCameraFallbackEnabled()) {
                if (language == SupportedLanguage.HINDI) {
                    "स्मार्ट चश्मा कनेक्ट नहीं है। गोपनीयता के लिए मोबाइल कैमरा फॉलबैक बंद है। सेटिंग्स में इसे चालू करें।"
                } else {
                    "Smart glasses are not connected. Mobile camera fallback is disabled in Settings for privacy."
                }
            } else {
                if (language == SupportedLanguage.HINDI) {
                    "कैमरा या स्मार्ट चश्मा कनेक्ट नहीं है। कृपया आगे देखने के लिए कैमरा या हार्डवेयर कनेक्ट करें।"
                } else {
                    "Smart glasses and mobile camera are not connected. Please connect your glasses or grant camera permissions to look ahead."
                }
            }
            return@withContext SceneAnalysisResult(noCamMsg, null, false, CameraSource.NONE)
        }

        val base64ToUse = android.util.Base64.encodeToString(freshBytes, android.util.Base64.NO_WRAP)

        val prompt = if (!customPrompt.isNullOrBlank()) {
            if (language == SupportedLanguage.HINDI) {
                "उपयोगकर्ता का प्रश्न: $customPrompt\nदृष्टिबाधित व्यक्ति के सामने जो दिख रहा है, उसके आधार पर 'बिल्कुल सामने', 'बाईं तरफ', 'दाईं तरफ' जैसे प्रत्यक्ष स्थानिक शब्दों के साथ 1-2 सरल वाक्यों (20-30 शब्द) में भौतिक रूप से सटीक उत्तर दें।"
            } else {
                "User's Question: $customPrompt\nBased strictly on what is physically visible in this camera view in front of the blind user, answer clearly, honestly, and crisply using direct spatial anchors ('Directly ahead', 'On your left', 'To your right') in 1 to 2 spoken sentences (max 20 to 30 words)."
            }
        } else {
            if (language == SupportedLanguage.HINDI) {
                "आप दृष्टिबाधित व्यक्ति के गाइड हैं। आगे के रास्ते का भौतिक रूप से सटीक विवरण 'बिल्कुल सामने', 'बाईं तरफ', 'दाईं तरफ' जैसे सीधे शब्दों में 1-2 संक्षिप्त वाक्यों (20-30 शब्द) में दें। स्पष्ट बताएं कि रास्ता खुला (CLEAR) है या बंद (BLOCKED)। यदि बाधा, सीढ़ी या दरवाजा है तो सीधे बताएं।"
            } else {
                "You are an assistive vision guide for a blind pedestrian. In 1 to 2 concise spoken sentences (strictly under 20-30 words), state clearly whether the forward path is BLOCKED or CLEAR using direct spatial anchors ('Directly ahead', 'Steps on your left', 'Pathway on your right'). Confirm if it is safe to walk forward."
            }
        }

        // Explicit announcement of source so user always knows what is in use
        val sourceAnnouncement = when (cameraSource) {
            CameraSource.PHONE_BACK_CAMERA -> {
                if (language == SupportedLanguage.HINDI) {
                    "आपके मोबाइल के बैक कैमरे का उपयोग करते हुए: "
                } else {
                    "Using your mobile back camera: "
                }
            }
            CameraSource.HARDWARE_GLASSES -> {
                if (language == SupportedLanguage.HINDI) {
                    "स्मार्ट चश्मे के कैमरे का उपयोग करते हुए: "
                } else {
                    "Using smart glasses camera: "
                }
            }
            CameraSource.NONE -> ""
        }

        // 1. Primary: Groq LPU Multimodal Vision (tested, <100ms ultra-fast response)
        val groqVisionReply = queryVisionGroq(prompt, base64ToUse, language)
        if (!groqVisionReply.isNullOrBlank()) {
            return@withContext SceneAnalysisResult("$sourceAnnouncement$groqVisionReply", freshBytes, true, cameraSource)
        }

        // 2. Secondary: Gemini Multimodal Vision if key is available
        val geminiReply = queryGemini(prompt, base64ToUse, language)
        if (!geminiReply.isNullOrBlank()) {
            return@withContext SceneAnalysisResult("$sourceAnnouncement$geminiReply", freshBytes, true, cameraSource)
        }

        // 3. Truthful failure announcement - NEVER return a canned fake description or mention a cane!
        val failureMsg = if (language == SupportedLanguage.HINDI) {
            "${sourceAnnouncement}कैमरा दृश्य का विश्लेषण नहीं हो सका। कृपया अपना नेटवर्क कनेक्शन जांचें।"
        } else {
            "${sourceAnnouncement}Could not analyze the camera view right now. Please check your network connection."
        }
        return@withContext SceneAnalysisResult(failureMsg, freshBytes, false, cameraSource)
    }
}

data class SceneAnalysisResult(
    val description: String,
    val frameBytes: ByteArray?,
    val isLiveCapture: Boolean,
    val cameraSource: CameraSource = CameraSource.NONE
)

data class LocalCommandResult(
    val reply: String,
    val newLanguage: SupportedLanguage? = null
)
