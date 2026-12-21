package com.pocketpalai.speech

import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.speech.tts.TextToSpeech
import com.facebook.react.bridge.JavaOnlyMap
import com.facebook.react.bridge.ReadableMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class RNSpeechModuleTest : SpeechModuleTest() {
  @Test
  fun callsWithNoSpeechToActOnSettleAtOnceAndStartNoEngine() {
    assertEquals("resolve null", call { stop(it) }.value)
    assertEquals("resolve false", call { pause(it) }.value)
    assertEquals("resolve false", call { resume(it) }.value)
    assertEquals("resolve false", call { isSpeaking(it) }.value)

    module.initialize(ducking)
    module.reset()
    val workerDone = CountDownLatch(1)
    module.initialize(object : ReadableMap by ducking {
      override fun hasKey(name: String): Boolean {
        workerDone.countDown()
        return ducking.hasKey(name)
      }
    })
    workerDone.await()
    assertEquals(0, TextToSpeech.instances.size)
  }

  @Test
  fun aStopThatOutlivesInvalidateSendsNoEvent() {
    ready()
    play("a")
    val (_, latch) = hangIn("stop") { stop(it) }
    module.invalidate()
    NativeSpeechSpec.events.clear()
    latch.countDown()
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(emptyList<String>(), NativeSpeechSpec.events)
  }

  @Test
  fun anEngineDroppedBeforeInvalidateSendsNoEventAfterIt() {
    ready()
    play("a")
    val (_, latch) = hangIn("getVoices") { getAvailableVoices("", it) }
    Handler.advance(27_000)
    module.invalidate()
    NativeSpeechSpec.events.clear()
    latch.countDown()
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(emptyList<String>(), NativeSpeechSpec.events)
  }

  @Test
  fun aSpeakThatOutlivesInvalidateSendsNoFocusEventAndKeepsNoFocus() {
    ready()
    val reading = CountDownLatch(1)
    val invalidated = CountDownLatch(1)
    TextToSpeech.hangs["speak a"] = CountDownLatch(1)
    speak("a", object : ReadableMap by ducking {
      override fun getBoolean(name: String): Boolean {
        reading.countDown()
        invalidated.await()
        return ducking.getBoolean(name)
      }
    })
    reading.await()
    module.invalidate()
    invalidated.countDown()
    waitUntil { "1 speak a" in TextToSpeech.calls }
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    assertEquals(emptyList<String>(), NativeSpeechSpec.events)

    TextToSpeech.hangs.getValue("speak a").countDown()
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertNull(AudioManager.holder)
  }

  @Test
  fun aFocusLossPausesSpeechWhileAnotherSpeakIsWaiting() {
    supportPausing()
    ready()
    play("a")
    val (_, latch) = hangIn("getVoices") { getAvailableVoices("", it) }
    speak("b")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    latch.countDown()
    ready()
    assertTrue("1 stop" in TextToSpeech.calls)
    assertTrue("1 speak b" !in TextToSpeech.calls)
  }

  @Test
  fun aHungSpeakReleasesFocusWhenItFails() {
    ready()
    val (result, _) = hangInSpeak("a")
    assertNotNull(AudioManager.holder)
    Handler.advance(27_000)
    assertEquals("reject speech_error: Failed to initialize TTS engine", result.value)
    assertNull(AudioManager.holder)
  }

  @Test
  fun stopReleasesFocusAtOnceWhileTheEngineHangs() {
    ready()
    hangInSpeak("a")
    assertNotNull(AudioManager.holder)
    call { stop(it) }
    assertNull(AudioManager.holder)
  }

  @Test
  fun focusIsReleasedAfterTheLastUtteranceWhileAnotherCallHangs() {
    ready()
    play("a")
    finish()
    ready()
    hangInSpeak("b", JavaOnlyMap())
    Handler.advance(4_999)
    assertNotNull(AudioManager.holder)
    Handler.advance(1)
    assertNull(AudioManager.holder)
  }

  @Test
  fun aFocusLossAndItsEndAreReportedWhileTheEngineHangs() {
    ready()
    hangInSpeak("a")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    assertEquals(listOf("onAudioInterruption began"), NativeSpeechSpec.events)
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    assertEquals(
      listOf("onAudioInterruption began", "onAudioInterruption ended"),
      NativeSpeechSpec.events
    )
  }

  @Test
  fun aPermanentFocusLossIsReportedWhileTheEngineHangs() {
    ready()
    hangInSpeak("a")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS)
    assertEquals(listOf("onAudioInterruption began"), NativeSpeechSpec.events)
  }

  @Test
  fun utteranceCallbacksReturnWhileTheEngineHangsAndAreSentInOrderAfterIt() {
    ready()
    speak("a")
    ready()
    val id = engine.lastUtteranceId
    val (_, latch) = hangInSpeak("b")
    with(engine.listener) {
      onStart(id)
      onRangeStart(id, 0, 1, 0)
      onStop(id, true)
      onError(id)
      onDone(id)
    }
    assertEquals(emptyList<String>(), NativeSpeechSpec.events)

    latch.countDown()
    ready()
    assertEquals(
      listOf("onStart", "onProgress", "onStopped", "onError", "onFinish"),
      NativeSpeechSpec.events
    )
  }

  /** The framework calls onInit with the instance's lock held, for each instance on its own thread. */
  @Test
  fun twoInstancesThatFailAtOnceDoNotDeadlock() {
    call { getEngines(it) }
    waitUntil { TextToSpeech.instances.size == 1 }
    Handler.advance(27_000)
    call { getEngines(it) }
    waitUntil { TextToSpeech.instances.size == 2 }

    val (older, newer) = TextToSpeech.instances
    val newerLocked = CountDownLatch(1)
    val olderReporting = CountDownLatch(1)
    val threads = listOf(
      thread(isDaemon = true) {
        synchronized(newer.startLock) {
          newerLocked.countDown()
          olderReporting.await()
          Thread.sleep(100)
          newer.report(TextToSpeech.ERROR)
        }
      },
      thread(isDaemon = true) {
        newerLocked.await()
        olderReporting.countDown()
        older.report(TextToSpeech.ERROR)
      }
    )
    threads.forEach { it.join() }
  }

  @Test
  fun setEngineKeepsTheEngineInUseAndRefusesAnUnknownOne() {
    ready()
    assertEquals("resolve null", call { setEngine("default", it) }.value)
    assertEquals(
      "reject engine_error: Engine 'x' is not available", call { setEngine("x", it) }.value
    )
    ready()
    assertEquals(1, TextToSpeech.instances.size)
  }

  @Test
  fun setEngineBeforeTheFirstStartRefusesAnEngineThatIsNotInstalledAndChangesNothing() {
    val refusal = "reject engine_error: Engine 'x' is not available"
    assertEquals(refusal, call { setEngine("x", it) }.value)
    val waiting = call { getEngines(it) }
    waitUntil { TextToSpeech.instances.isNotEmpty() }
    assertEquals(refusal, call { setEngine("x", it) }.value)

    ready()
    assertTrue(waiting.value!!.startsWith("resolve"))
    assertEquals(1, TextToSpeech.instances.size)
    assertNull(engine.engine)
  }

  @Test
  fun setEngineBeforeTheFirstStartStartsAnInstalledEngine() {
    val switched = call { setEngine(PackageManager.ENGINE, it) }
    waitUntil { TextToSpeech.instances.isNotEmpty() }
    assertEquals(PackageManager.ENGINE, engine.engine)
    ready()
    assertEquals("resolve null", switched.value)
    assertEquals(1, TextToSpeech.instances.size)
  }

  @Test
  fun setEngineFinishesTheQueuedCallsOnTheOldEngineThenSwitches() {
    ready()
    val (_, latch) = hangIn("getVoices") { getAvailableVoices("", it) }
    speak("a")
    val switched = call { setEngine("other", it) }
    latch.countDown()
    waitUntil { TextToSpeech.instances.size == 2 }
    assertEquals(
      listOf("1 getVoices", "1 speak a", "1 stop", "1 stop", "1 shutdown"),
      TextToSpeech.calls
    )
    assertEquals("other", engine.engine)
    assertNull(switched.value)
    ready()
    assertEquals("resolve null", switched.value)
  }
}
