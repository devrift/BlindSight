package com.example.data.repository

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.util.Log
import com.example.BuildConfig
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

    companion object {
        // Same-origin hosted vision. The phone can use this when no Raspberry Pi
        // gateway is configured, and the provider key stays in Vercel's
        // server-only environment just as it does on the Pi. CI can point the
        // same code at a Vercel preview to test the server being shipped.
        private val hostedVisionUrl = BuildConfig.HOSTED_VISION_URL
    }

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

    // The secrets Gradle plugin inlines .env values raw into BuildConfig.java, so
    // an empty value does not even compile. Every key therefore carries a
    // placeholder in .env.example, and a placeholder must never be mistaken for a
    // credential: before this, getGeminiApiKey() could hand a caller the literal
    // string "default" and the app would send it as a Bearer token.
    private fun buildConfigKey(name: String): String {
        val raw = try {
            val field = Class.forName("com.example.BuildConfig").getField(name)
            (field.get(null) as? String) ?: ""
        } catch (_: Throwable) {
            ""
        }
        val value = raw.trim()
        val placeholders = setOf("", "none", "default", "\"\"", "\"\"\"\"")
        return if (value.lowercase() in placeholders) "" else value
    }

    // --- Gemini API Key Access ---
    fun getGeminiApiKey(): String {
        val saved = prefs.getString("gemini_api_key", "") ?: ""
        if (saved.isNotBlank()) return saved

        // No hardcoded fallback, for the same reason as getGroqApiKey below: a
        // second real key was stored here backwards and reversed at runtime.
        // Blank means "not configured", and queryGemini already returns null on
        // a blank key, which sends the caller to its offline answers.
        return buildConfigKey("GEMINI_API_KEY")
    }

    fun setGeminiApiKey(key: String) {
        prefs.edit().putString("gemini_api_key", key.trim()).apply()
    }

    // --- Groq API Key Access ---
    fun getGroqApiKey(): String {
        val saved = prefs.getString("groq_api_key", "") ?: ""
        if (saved.isNotBlank()) return saved

        // Reflection on purpose: the secrets plugin generates this BuildConfig
        // field from .env / .env.example, and its quoting rules have broken CI
        // twice. Reading reflectively compiles whether or not the field exists.
        //
        // There is deliberately no hardcoded fallback here any more. This
        // function used to return a real Groq key that was stored backwards and
        // reversed at runtime, which kept it out of sight of a secret scanner
        // while shipping it inside every published APK. An empty result now
        // means "no key", and the callers ask the gateway instead - see
        // queryGroqViaGateway(). The gateway holds the key in its own
        // environment, so a phone never has to.
        return buildConfigKey("GROQ_API_KEY")
    }

    fun setGroqApiKey(key: String) {
        prefs.edit().putString("groq_api_key", key.trim()).apply()
    }

    // --- Gateway-proxied model calls ---
    // The phone no longer carries a model API key. The Raspberry Pi gateway
    // holds one in its own environment and answers on /api/llm, so a published
    // APK contains no credential to extract. Without a reachable gateway, and
    // without a key the user typed into settings, these calls return null and
    // the caller falls back to the offline answers it already had.
    /**
     * Attach the optional gateway token only to a URL on the configured
     * gateway. This one choke point is used by both JSON and audio posts, so a
     * future caller cannot accidentally send the token to a provider or a
     * scanned LAN camera.
     */
    private fun attachGatewayAuthorization(conn: HttpURLConnection) {
        val gatewayToken = getGatewayToken()
        if (gatewayToken.isNotEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer $gatewayToken")
        }
    }

    private fun postToGateway(path: String, body: String, readTimeoutMs: Int): String? {
        val base = getGatewayUrl().trimEnd('/')
        if (base.isBlank()) return null
        return try {
            val conn = URL("$base$path").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "BlindSight-Android/1.7")
            // The gateway can require a token. Sent only when one is set, so an open
            // gateway behaves exactly as before and an existing install is unaffected.
            //
            // Attached HERE ONLY, deliberately. Two other call sites in this file post
            // straight to api.groq.com and would send the gateway's token to a third
            // party, and fetchLatestHardwareFrame scans arbitrary LAN hosts such as
            // 192.168.4.2/capture, which would hand it to whoever answers. This is the
            // one function whose base URL is the configured gateway.
            attachGatewayAuthorization(conn)
            conn.connectTimeout = 4000
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                // A 503 here means the gateway has no key of its own. A 401 means it
                // is protecting itself and this app has no token to offer. Both are
                // worth a log line and nothing more: the caller has offline answers,
                // and those say they are offline.
                if (conn.responseCode == 401) {
                    Log.w("CompanionRepository", "Gateway $path needs a token this app does not have; using offline answers")
                } else {
                    Log.w("CompanionRepository", "Gateway $path answered HTTP ${conn.responseCode}")
                }
                null
            }
        } catch (e: Exception) {
            Log.w("CompanionRepository", "Gateway $path unreachable: ${e.message}")
            null
        }
    }

    private fun queryGroqViaGateway(sysInstruction: String, prompt: String): String? {
        val history = JSONArray()
        for (chat in _history.value.takeLast(8)) {
            if (chat.text.equals(prompt, ignoreCase = true) && chat.isUser) continue
            history.put(JSONObject().apply {
                put("role", if (chat.isUser) "user" else "assistant")
                put("content", chat.text)
            })
        }
        val body = JSONObject().apply {
            put("system", sysInstruction)
            put("prompt", prompt)
            put("history", history)
        }.toString()
        val response = postToGateway("/api/llm", body, 12000) ?: return null
        return try {
            val content = JSONObject(response)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
            if (content.isNullOrBlank()) null else content
        } catch (e: Exception) {
            Log.w("CompanionRepository", "Gateway reply did not parse: ${e.message}")
            null
        }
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

    /**
     * True only when the user deliberately entered a gateway address.
     *
     * The default 192.168.4.1 is the glasses' own setup hotspot. On a normal
     * phone network it is unreachable, and waiting for that connection before
     * trying the hosted endpoint added seconds to every camera request. The
     * default is therefore not treated as a user-chosen gateway.
     */
    private fun hasCustomGateway(): Boolean {
        val saved = prefs.getString("gateway_url", "")?.trim().orEmpty()
        return saved.isNotBlank() &&
            !saved.contains("blindsightai.vercel.app") &&
            !saved.contains("blindsightpage.vercel.app")
    }

    /**
     * The gateway's optional BLINDSIGHT_API_TOKEN. Empty means the gateway is open,
     * which is its default.
     *
     * Filtered through the same placeholder set as the model keys: a template value
     * like "none" sent as a bearer token comes back 401 and reads as a broken
     * gateway rather than as an unconfigured one.
     *
     * SettingsDialog now has a gateway section with an address field and a masked
     * token field, saved through BlindSightViewModel.setGatewayToken. The token is
     * deliberately NOT copied into UiState - only whether one is configured - so a
     * state dump or an observer cannot expose it. The field is write-only: leaving
     * it blank keeps the saved token, and a separate button clears it.
     *
     * Turning the token on at the gateway without entering it here still means the
     * protected routes answer 401 and the app falls back to its offline answers.
     * That is the honest outcome, not a silent failure: those answers say they are
     * offline, and the 401 is logged without the token.
     */
    fun getGatewayToken(): String {
        val saved = prefs.getString("gateway_token", "")?.trim() ?: ""
        val placeholders = setOf("", "none", "default")
        return if (saved.lowercase() in placeholders) "" else saved
    }

    fun setGatewayToken(token: String) {
        prefs.edit().putString("gateway_token", token.trim()).apply()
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
                val base = if (found.contains(":5000")) {
                    found.substringBefore("/health")
                } else {
                    found.substringBefore("/capture")
                }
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

    suspend fun checkHardwareConnection(): Boolean = withContext(Dispatchers.IO) {
        val candidates = mutableListOf<String>()
        val saved = getGatewayUrl()
        if (saved.isNotBlank()) {
            candidates.addAll(buildCandidateEndpoints(saved))
        }
        candidates.add("http://192.168.4.1:5000/health")
        candidates.add("http://192.168.4.1/capture")
        candidates.add("http://192.168.4.1/")
        candidates.add("http://192.168.4.1:5000")
        candidates.add("http://192.168.4.2/capture")

        for (endpoint in candidates) {
            try {
                val url = URL(endpoint)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.setRequestProperty("User-Agent", "BlindSight-Android/1.0.0")
                try {
                    val code = conn.responseCode
                    if (code in 200..399) {
                        _telemetry.value = _telemetry.value.copy(isHardwareConnected = true)
                        return@withContext true
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {}
        }

        // If direct candidate checks failed, attempt automatic hotspot discovery
        val discovered = autoDiscoverGlasses()
        if (discovered != null) {
            return@withContext true
        }

        _telemetry.value = _telemetry.value.copy(isHardwareConnected = false)
        return@withContext false
    }

    suspend fun fetchLatestHardwareFrame(): ByteArray? = withContext(Dispatchers.IO) {
        val candidates = mutableListOf<String>()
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
                conn.connectTimeout = 2500
                conn.readTimeout = 3500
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

    suspend fun captureFreshFrameWithSource(): CameraFrameData = withContext(Dispatchers.IO) {
        // 1. Check hardware glasses first
        val hwFrame = fetchLatestHardwareFrame()
        if (hwFrame != null && hwFrame.isNotEmpty()) {
            return@withContext CameraFrameData(hwFrame, CameraSource.HARDWARE_GLASSES)
        }

        // 2. Fall back to live capture from mobile back camera if enabled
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
                // The real level is read above; when the system will not give it,
                // say so. This branch used to report a fixed, confident percentage
                // that no code had measured.
                "I could not read the battery level."
            }
        } catch (e: Exception) {
            "I could not read the battery level."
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
                "हार्डवेयर स्थिति: $glassesStr $camStr दूरी सेंसर ${if (isGlasses) "सक्रिय हैं।" else "कनेक्ट नहीं हैं।"} माइक्रोफोन केवल तब सुनता है जब आप अनुरोध शुरू करते हैं। आपकी अनुमति के बिना कोई भी बैकग्राउंड कैमरा रिकॉर्डिंग नहीं होती।"
            } else {
                val glassesStr = if (isGlasses) "Smart glasses are connected." else "Smart glasses are disconnected."
                val camStr = if (isGlasses) "Using smart glasses camera for vision." else if (isFallback) "When vision is requested, BlindSight uses your mobile back camera and explicitly announces 'Using your mobile back camera'." else "Mobile camera fallback is disabled."
                "Hardware status: $glassesStr $camStr Distance sensors are ${if (isGlasses) "active." else "disconnected, so nothing has been measured."} The microphone opens only after you tap the center button. Audio for that tap goes to Android's speech service, and BlindSight pauses the microphone while it speaks or thinks. There is no continuous wake-word listener and no background recording service, so nothing is captured while the app is off screen."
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
            val hwStatus = if (tel.isHardwareConnected) "Distance sensors connected: ${tel.alert.description}" else "Distance sensors: disconnected, nothing measured"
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

        val envContext = locationWeatherHelper.getEnvironmentalContext()
        val factsList = _facts.value
        val factsBlock = if (factsList.isNotEmpty()) {
            "\n[Saved Memory: " + factsList.joinToString("; ") { it.text } + "]\n"
        } else ""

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

        // No key of our own: let the gateway spend its key on this question.
        // Vision calls cannot do this - /api/llm carries text only - so they
        // still need a key in settings and return null without one.
        if (apiKey.isBlank()) {
            return@withContext queryGroqViaGateway(sysInstruction, prompt)
        }

        val models = listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
        for (m in models) {
            try {
                val url = URL("https://api.groq.com/openai/v1/chat/completions")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("User-Agent", "BlindSight-Android/1.7")
                conn.connectTimeout = 4000
                conn.readTimeout = 8000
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
                    val content = message?.optString("content")?.trim()
                    if (!content.isNullOrBlank()) {
                        return@withContext content
                    }
                }
            } catch (e: Exception) {
                Log.w("CompanionRepository", "Groq model $m error: ${e.message}")
            }
        }
        return@withContext null
    }

    // --- Speech-To-Text ---
    /**
     * Result of a transcription attempt.
     *
     * A blank transcript has two very different causes: the service answered
     * successfully and heard no words, or no service could be reached at all.
     * The UI must not tell a blind user "I didn't hear anything" when the
     * phone actually recorded them but the network/gateway failed.
     */
    data class SpeechTranscriptionResult(
        val text: String? = null,
        val serviceSucceeded: Boolean = false,
        val attempted: Boolean = false,
        val source: String? = null,
        val error: String? = null
    )

    private fun whisperLanguageCode(lang: SupportedLanguage): String = when (lang) {
        SupportedLanguage.HINDI -> "hi"
        SupportedLanguage.PUNJABI -> "pa"
        SupportedLanguage.BENGALI -> "bn"
        SupportedLanguage.ENGLISH -> "en"
    }

    private fun cleanTranscript(raw: String): String {
        val text = raw.trim()
        val low = text.lowercase()
        return if (low in listOf("thank you.", "thank you", "silence", "(silence)", "you", "none")) {
            ""
        } else {
            text
        }
    }

    /**
     * Compatibility wrapper for callers that only want the words.
     *
     * There is deliberately no early return for a missing Groq key any more:
     * that skipped the gateway, which owns the credential for a phone that has
     * none. Callers that need to distinguish silence from a service outage
     * should use [transcribeSpeech] instead.
     */
    suspend fun transcribeGroqWhisper(
        wavBytes: ByteArray,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = transcribeSpeech(wavBytes, lang).text?.takeIf { it.isNotBlank() }

    /**
     * Transcribe a recorded command, preferring a user-supplied Groq key and
     * otherwise using the gateway's keyless-phone endpoint.
     *
     * The gateway route is `/api/transcribe`; it accepts raw WAV bytes and a
     * language tag and keeps the provider key on the Pi. This function never
     * sends the gateway bearer token to api.groq.com, nor a provider key to
     * the gateway.
     */
    suspend fun transcribeSpeech(
        wavBytes: ByteArray,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): SpeechTranscriptionResult = withContext(Dispatchers.IO) {
        if (wavBytes.size < 400) {
            return@withContext SpeechTranscriptionResult(
                text = "",
                error = "audio_too_short"
            )
        }

        val apiKey = getGroqApiKey()
        if (apiKey.isNotBlank()) {
            val direct = transcribeWithGroqDirect(wavBytes, lang, apiKey)
            if (direct.serviceSucceeded) {
                return@withContext direct
            }
            Log.w(
                "CompanionRepository",
                "Direct Groq transcription failed (${direct.error}); trying gateway"
            )
            val gateway = transcribeWithGateway(wavBytes, lang)
            return@withContext if (gateway.serviceSucceeded) {
                gateway
            } else {
                direct.copy(
                    attempted = true,
                    error = gateway.error ?: direct.error,
                    source = gateway.source ?: direct.source
                )
            }
        }

        // The normal phone path: no provider credential is stored on device.
        transcribeWithGateway(wavBytes, lang)
    }

    private fun transcribeWithGroqDirect(
        wavBytes: ByteArray,
        lang: SupportedLanguage,
        apiKey: String
    ): SpeechTranscriptionResult {
        var conn: HttpURLConnection? = null
        return try {
            val boundary = "----BlindSightBoundary" + System.currentTimeMillis()
            val lineEnd = "\r\n"
            val twoHyphens = "--"
            val languageCode = whisperLanguageCode(lang)
            val whisperPrompt = when (lang) {
                SupportedLanguage.HINDI -> "ब्लाइंडसाइट वॉइस कमांड, रास्ता, समय, सहायता"
                SupportedLanguage.PUNJABI -> "ਬਲਾਇੰਡਸਾਈਟ ਆਵਾਜ਼ ਕਮਾਂਡ"
                SupportedLanguage.BENGALI -> "ব্লাইন্ডসাইট ভয়েস কমান্ড"
                SupportedLanguage.ENGLISH -> "BlindSight voice command, navigation, call, alarm, timer, app"
            }

            val url = URL("https://api.groq.com/openai/v1/audio/transcriptions")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Accept", "application/json")
                connectTimeout = 5000
                readTimeout = 12000
                doOutput = true
            }

            conn.outputStream.use { os ->
                val writer = java.io.PrintWriter(java.io.OutputStreamWriter(os, "UTF-8"), true)

                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"model\"").append(lineEnd).append(lineEnd)
                writer.append("whisper-large-v3-turbo").append(lineEnd)

                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"language\"").append(lineEnd).append(lineEnd)
                writer.append(languageCode).append(lineEnd)

                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"prompt\"").append(lineEnd).append(lineEnd)
                writer.append(whisperPrompt).append(lineEnd)

                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"response_format\"").append(lineEnd).append(lineEnd)
                writer.append("json").append(lineEnd)

                writer.append(twoHyphens).append(boundary).append(lineEnd)
                writer.append("Content-Disposition: form-data; name=\"temperature\"").append(lineEnd).append(lineEnd)
                writer.append("0.0").append(lineEnd)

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
                val raw = JSONObject(resText).optString("text", "")
                SpeechTranscriptionResult(
                    text = cleanTranscript(raw),
                    serviceSucceeded = true,
                    attempted = true,
                    source = "groq"
                )
            } else {
                val status = conn.responseCode
                Log.w("CompanionRepository", "Groq whisper HTTP $status")
                SpeechTranscriptionResult(
                    attempted = true,
                    source = "groq",
                    error = when (status) {
                        401, 403 -> "provider_auth_failed"
                        429 -> "provider_rate_limited"
                        else -> "provider_http_$status"
                    }
                )
            }
        } catch (e: Exception) {
            Log.e("CompanionRepository", "Groq Whisper STT failed: ${e.message}", e)
            SpeechTranscriptionResult(
                attempted = true,
                source = "groq",
                error = "provider_unreachable"
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun transcribeWithGateway(
        wavBytes: ByteArray,
        lang: SupportedLanguage
    ): SpeechTranscriptionResult {
        val base = getGatewayUrl().trimEnd('/')
        if (base.isBlank()) {
            return SpeechTranscriptionResult(error = "gateway_not_configured")
        }
        if (wavBytes.size > 12 * 1024 * 1024) {
            return SpeechTranscriptionResult(error = "audio_too_large")
        }

        var conn: HttpURLConnection? = null
        return try {
            val languageTag = java.net.URLEncoder.encode(lang.bcp47, "UTF-8")
            val url = URL("$base/api/transcribe?lang=$languageTag")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "audio/wav")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "BlindSight-Android/1.7")
                // This token belongs only to the configured gateway. Direct
                // provider calls use their own separate Authorization header.
                attachGatewayAuthorization(this)
                connectTimeout = 4000
                readTimeout = 15000
                doOutput = true
                setFixedLengthStreamingMode(wavBytes.size)
            }
            conn.outputStream.use { it.write(wavBytes) }

            when (val status = conn.responseCode) {
                200 -> {
                    val resText = conn.inputStream.bufferedReader().use { it.readText() }
                    val raw = JSONObject(resText).optString("text", "")
                    SpeechTranscriptionResult(
                        text = cleanTranscript(raw),
                        serviceSucceeded = true,
                        attempted = true,
                        source = "gateway"
                    )
                }
                else -> {
                    Log.w("CompanionRepository", "Gateway /api/transcribe HTTP $status")
                    SpeechTranscriptionResult(
                        attempted = true,
                        source = "gateway",
                        error = when (status) {
                            401, 403 -> "gateway_auth_required"
                            413 -> "audio_too_large"
                            503 -> "gateway_transcription_unavailable"
                            else -> "gateway_http_$status"
                        }
                    )
                }
            }
        } catch (e: Exception) {
            Log.w("CompanionRepository", "Gateway /api/transcribe unreachable: ${e.message}")
            SpeechTranscriptionResult(
                attempted = true,
                source = "gateway",
                error = "gateway_unreachable"
            )
        } finally {
            conn?.disconnect()
        }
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
            "gemini-2.0-flash",
            "gemini-1.5-flash"
        )

        val envContext = locationWeatherHelper.getEnvironmentalContext()
        val factsList = _facts.value
        val factsBlock = if (factsList.isNotEmpty()) {
            "\n[Saved Memory: " + factsList.joinToString("; ") { it.text } + "]\n"
        } else ""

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
                put("maxOutputTokens", 120)
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingBudget", 0)
                })
            })
        }.toString()

        for (model in candidateModels) {
            try {
                // Keep the credential out of the URL. Android and proxy logs
                // commonly retain request URLs, and a query-string key would be
                // written there even though it is user-supplied.
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", apiKey)
                conn.connectTimeout = 4000
                conn.readTimeout = 8000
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
                    val text = parts?.optJSONObject(0)?.optString("text")?.trim()
                    if (!text.isNullOrBlank()) {
                        return@withContext text
                    }
                } else if (conn.responseCode == 429) {
                    Log.w("CompanionRepository", "Model $model returned 429, trying next candidate...")
                    continue
                } else {
                    Log.w("CompanionRepository", "Model $model returned HTTP ${conn.responseCode}, trying next fallback...")
                }
            } catch (e: Exception) {
                Log.w("CompanionRepository", "Model $model exception: ${e.message}")
            }
        }

        return@withContext null
    }

    private fun visionSystemInstruction(lang: SupportedLanguage): String {
        return if (lang == SupportedLanguage.HINDI) {
            "आप ब्लाइंडसाइट हैं — दृष्टिबाधित उपयोगकर्ताओं के लिए समर्पित पर्सनल विज़न गाइड और आँखें। कैमरे में जो भौतिक रूप से दिख रहा है, उसे 1-2 सीधे, सटीक वाक्यों (20-30 शब्द) में बताएं। स्थानिक दिशाएं: सीधे 'बिल्कुल आपके सामने', 'बाईं तरफ सीढ़ियां', 'दाईं तरफ खुला रास्ता' जैसे प्रत्यक्ष शब्दों का उपयोग करें। '12 बजे की दिशा' जैसे शब्द न बोलें। रास्ता खुला (CLEAR) है या बंद (BLOCKED), बाधाएं और खतरे स्पष्ट बताएं। कभी भी सफेद छड़ी (cane) का उल्लेख न करें — ब्लाइंडसाइट छड़ी का आधुनिक इलेक्ट्रॉनिक विकल्प है।"
        } else {
            "You are BlindSight — the dedicated AI visual guide and eyes for a blind user. Describe what is genuinely in front of the user with immediate physical and spatial clarity in 1 to 2 concise spoken sentences (strictly under 20-30 words). Spatial Anchors: Use direct anchors like 'Directly ahead', 'Steps down on your left', 'Clear pathway to your right'. NEVER use repetitive clock phrases like 'at your 12 o'clock'. Mention whether the path is open (CLEAR) or blocked (BLOCKED), key objects, distances, and hazards. Never mention white cane or cane — BlindSight is designed as an advanced electronic replacement for canes."
        }
    }

    /**
     * Keyless vision path. The gateway owns the provider credential and
     * accepts an image on /api/llm, then returns the same choices shape as the
     * direct Groq call. Without this, a phone with no provider key can capture
     * a frame but can never analyse it.
     */
    private suspend fun queryVisionViaGateway(
        prompt: String,
        imageBase64: String,
        lang: SupportedLanguage
    ): String? = withContext(Dispatchers.IO) {
        if (imageBase64.isBlank()) return@withContext null
        val body = JSONObject().apply {
            put("system", visionSystemInstruction(lang))
            put("prompt", prompt)
            put("lang", lang.code)
            put("image", "data:image/jpeg;base64,$imageBase64")
        }.toString()

        // With no user-configured gateway, go straight to the hosted endpoint.
        // The default address is the glasses setup hotspot; waiting for it on a
        // normal phone network only delays the real answer.
        if (hasCustomGateway()) {
            val base = getGatewayUrl().trimEnd('/')
            queryVisionEndpoint(
                url = "$base/api/llm",
                body = body,
                attachGatewayToken = true
            )?.let { return@withContext it }
        }

        // Hosted fallback (and default path): /api/ai returns
        // {reply, imageAttached} and applies the same server-side provider
        // configuration as the web app. No provider key is in this APK.
        queryVisionEndpoint(
            url = hostedVisionUrl,
            body = body,
            attachGatewayToken = false
        )
    }

    private fun queryVisionEndpoint(
        url: String,
        body: String,
        attachGatewayToken: Boolean
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "BlindSight-Android/1.8")
                if (attachGatewayToken) attachGatewayAuthorization(this)
                connectTimeout = 4000
                readTimeout = 30000
                doOutput = true
                setFixedLengthStreamingMode(bytes.size)
            }
            conn = connection
            connection.outputStream.use { it.write(bytes) }

            if (connection.responseCode != 200) {
                Log.w("CompanionRepository", "Vision endpoint HTTP ${connection.responseCode}")
                return null
            }
            val resText = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(resText)
            val content = json.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
                ?.ifBlank { null }
                ?: json.optString("reply").trim().ifBlank { null }
            // A camera answer is only accepted when the server confirms that
            // it actually sent this frame to a vision provider. A text-only
            // answer must never be spoken as a description of the path.
            val imageAttached = json.optBoolean("image_attached", false) ||
                json.optBoolean("imageAttached", false)
            if (imageAttached && content != null) {
                content
            } else {
                Log.w("CompanionRepository", "Vision endpoint did not confirm the camera frame")
                null
            }
        } catch (e: Exception) {
            Log.w("CompanionRepository", "Vision endpoint unreachable: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    // --- Groq LPU Ultra-Fast Multimodal Vision (qwen/qwen3.8-27b, <100ms) ---
    suspend fun queryVisionGroq(
        prompt: String,
        imageBase64: String,
        lang: SupportedLanguage = SupportedLanguage.ENGLISH
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = getGroqApiKey()
        if (apiKey.isBlank() || imageBase64.isBlank()) return@withContext null

        val sysInstruction = visionSystemInstruction(lang)

        try {
            val url = URL("https://api.groq.com/openai/v1/chat/completions")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "BlindSight-Android/1.7")
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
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
                put("max_tokens", 250)
                put("temperature", 0.5)
            }.toString()

            conn.outputStream.use { os ->
                os.write(body.toByteArray(Charsets.UTF_8))
            }

            if (conn.responseCode == 200) {
                val resText = conn.inputStream.bufferedReader().use { it.readText() }
                val resJson = JSONObject(resText)
                val choices = resJson.optJSONArray("choices")
                val message = choices?.optJSONObject(0)?.optJSONObject("message")
                val content = message?.optString("content")?.trim()
                if (!content.isNullOrBlank()) {
                    return@withContext content
                }
            } else {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }
                Log.w("CompanionRepository", "Groq vision HTTP ${conn.responseCode}: $err")
            }
        } catch (e: Exception) {
            Log.e("CompanionRepository", "Groq vision failed: ${e.message}", e)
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

        // Keyless phone first: the gateway holds the provider key. If the user
        // did enter a direct key, try the direct providers first and keep the
        // gateway as a fallback rather than adding a network hop to every scan.
        val directVisionConfigured = getGroqApiKey().isNotBlank() || getGeminiApiKey().isNotBlank()
        if (!directVisionConfigured) {
            val gatewayReply = queryVisionViaGateway(prompt, base64ToUse, language)
            if (!gatewayReply.isNullOrBlank()) {
                return@withContext SceneAnalysisResult("$sourceAnnouncement$gatewayReply", freshBytes, true, cameraSource)
            }
        }

        // 1. Primary direct provider: Groq LPU Multimodal Vision.
        val groqVisionReply = queryVisionGroq(prompt, base64ToUse, language)
        if (!groqVisionReply.isNullOrBlank()) {
            return@withContext SceneAnalysisResult("$sourceAnnouncement$groqVisionReply", freshBytes, true, cameraSource)
        }

        // 2. Secondary direct provider: Gemini Multimodal Vision.
        val geminiReply = queryGemini(prompt, base64ToUse, language)
        if (!geminiReply.isNullOrBlank()) {
            return@withContext SceneAnalysisResult("$sourceAnnouncement$geminiReply", freshBytes, true, cameraSource)
        }

        // 3. A user-supplied key may be absent or rejected; the gateway is the
        // keyless fallback and may still have a provider configured.
        if (directVisionConfigured) {
            val gatewayReply = queryVisionViaGateway(prompt, base64ToUse, language)
            if (!gatewayReply.isNullOrBlank()) {
                return@withContext SceneAnalysisResult("$sourceAnnouncement$gatewayReply", freshBytes, true, cameraSource)
            }
        }

        // 4. Truthful failure announcement - NEVER return a canned fake description or mention a cane!
        val failureMsg = if (language == SupportedLanguage.HINDI) {
            "${sourceAnnouncement}कैमरा दृश्य का विश्लेषण नहीं हो सका। कृपया अपना इंटरनेट कनेक्शन जांचें या बाद में फिर कोशिश करें।"
        } else {
            "${sourceAnnouncement}Could not analyze the camera view right now. Please check your internet connection or try again."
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
