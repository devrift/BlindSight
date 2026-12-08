package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.ReflexAlert
import com.example.data.model.SupportedLanguage
import com.example.data.repository.CompanionRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("BlindSight", appName)
  }

  @Test
  fun `repository gateway defaults and url extraction work`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = CompanionRepository(context)

    assertEquals("http://192.168.4.1:5000", repo.getGatewayUrl())

    repo.setGatewayUrl("http://192.168.4.1/")
    assertEquals("http://192.168.4.1", repo.getGatewayUrl())

    assertEquals(
      "http://192.168.4.1:5000",
      repo.extractBaseUrl("http://192.168.4.1:5000/health")
    )
    assertEquals(
      "http://192.168.4.1",
      repo.extractBaseUrl("http://192.168.4.1/capture")
    )

    val endpoints = repo.buildCandidateEndpoints("192.168.4.1")
    assertTrue(endpoints.contains("http://192.168.4.1:5000/health"))
    assertTrue(endpoints.contains("http://192.168.4.1/capture"))
    assertTrue(repo.buildCandidateEndpoints("https://blindsightai.vercel.app").isEmpty())
  }

  @Test
  fun `repository telemetry memory and local commands work`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = CompanionRepository(context)

    val stopTel = repo.updateSensors(100, 18, 100)
    assertEquals(ReflexAlert.STOP, stopTel.alert)

    val steerRight = repo.updateSensors(30, 80, 120)
    assertEquals(ReflexAlert.STEER_RIGHT, steerRight.alert)

    val clearTel = repo.updateSensors(150, 150, 150)
    assertEquals(ReflexAlert.CLEAR, clearTel.alert)

    val added = repo.addFact("keys are on the table")
    assertTrue(added.contains("Remembered"))
    assertFalse(repo.facts.value.isEmpty())

    val whereRes = repo.evaluateLocalCommand("where are my keys", SupportedLanguage.ENGLISH)
    assertNotNull(whereRes)
    assertTrue(whereRes!!.reply.contains("keys are on the table"))

    val timeRes = repo.evaluateLocalCommand("what time is it", SupportedLanguage.ENGLISH)
    assertNotNull(timeRes)
    assertTrue(timeRes!!.reply.contains("current time"))
  }

  @Test
  fun `api keys and camera switching work cleanly`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = CompanionRepository(context)

    assertTrue(repo.getGroqApiKey().isNotBlank())
    assertFalse(repo.isFrontCamera())
    assertTrue(repo.switchCamera())
    assertTrue(repo.isFrontCamera())
    assertFalse(repo.switchCamera())
    assertFalse(repo.isFrontCamera())

    // Disconnected glasses + no camera permission in Robolectric returns NONE promptly
    val frame = repo.captureFreshFrameWithSource()
    assertEquals(com.example.data.model.CameraSource.NONE, frame.source)
  }
}
