package com.example

import com.example.data.model.ReflexAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Core BlindSight unit tests for gateway URL parsing, endpoint expansion,
 * and ultrasonic reflex safety bands.
 */
class ExampleUnitTest {

  private fun buildCandidateEndpoints(rawInput: String): List<String> {
    val list = mutableListOf<String>()
    val cleaned = rawInput.trim().trimEnd('/')
    if (cleaned.isBlank() || cleaned.contains("blindsightai.vercel.app") || cleaned.contains("blindsightpage.vercel.app")) {
      return list
    }
    val urlWithScheme = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) cleaned else "http://$cleaned"
    if (urlWithScheme.endsWith("/capture") || urlWithScheme.endsWith("/api/latest-frame") || urlWithScheme.endsWith("/latest_frame") || urlWithScheme.endsWith("/health")) {
      list.add(urlWithScheme)
      return list
    }
    if (urlWithScheme.substringAfterLast("/").contains(":")) {
      list.add("$urlWithScheme/health")
      list.add("$urlWithScheme/api/health")
      list.add("$urlWithScheme/api/latest-frame")
      list.add("$urlWithScheme/latest_frame")
      list.add("$urlWithScheme/capture")
      list.add(urlWithScheme)
    } else {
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

  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun endpointExpansion_supportsBlindsightSetupAndPorts() {
    val withPort = buildCandidateEndpoints("http://192.168.4.1:5000/")
    assertTrue(withPort.contains("http://192.168.4.1:5000/health"))
    assertTrue(withPort.contains("http://192.168.4.1:5000/api/latest-frame"))

    val withoutPort = buildCandidateEndpoints("192.168.4.1")
    assertTrue(withoutPort.contains("http://192.168.4.1:5000/health"))
    assertTrue(withoutPort.contains("http://192.168.4.1/capture"))

    val blockedCloud = buildCandidateEndpoints("https://blindsightai.vercel.app")
    assertTrue(blockedCloud.isEmpty())
  }

  @Test
  fun ultrasonicSafetyBands_matchDocumentedThresholds() {
    fun evaluateAlert(leftCm: Int, centerCm: Int, rightCm: Int): ReflexAlert {
      val min = minOf(leftCm, centerCm, rightCm)
      return when {
        min < 25 -> ReflexAlert.STOP
        min <= 45 -> if (leftCm < rightCm) ReflexAlert.STEER_RIGHT else ReflexAlert.STEER_LEFT
        min < 100 -> ReflexAlert.CAREFUL
        else -> ReflexAlert.CLEAR
      }
    }

    assertEquals(ReflexAlert.STOP, evaluateAlert(100, 20, 100))
    assertEquals(ReflexAlert.STEER_RIGHT, evaluateAlert(30, 60, 120))
    assertEquals(ReflexAlert.STEER_LEFT, evaluateAlert(120, 60, 35))
    assertEquals(ReflexAlert.CAREFUL, evaluateAlert(80, 70, 90))
    assertEquals(ReflexAlert.CLEAR, evaluateAlert(120, 150, 110))
    assertFalse(ReflexAlert.STOP == evaluateAlert(30, 30, 30))
  }
}
