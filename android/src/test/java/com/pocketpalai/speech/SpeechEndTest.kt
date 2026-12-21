package com.pocketpalai.speech

import android.media.AudioManager
import android.os.Handler
import android.speech.tts.TextToSpeech
import com.facebook.react.bridge.Promise
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Every utterance whose speak() resolved ends once, also when the module drops it itself. */
class SpeechEndTest : SpeechModuleTest() {
  @Before
  fun start() {
    supportPausing()
    ready()
  }

  private fun id(speak: Result) = speak.await().substringAfter("resolve ")

  private fun events() = NativeSpeechSpec.utteranceEvents.toList()

  private fun ends() = events().filter {
    it.substringBefore(" ") in setOf("onFinish", "onError", "onStopped")
  }

  private fun stopped(speaks: List<Result>) = speaks.map { "onStopped ${id(it)}" }

  /** "a" plays, "b" and "c" wait. */
  private fun playThree(): List<Result> {
    play("a")
    speak("b")
    speak("c")
    ready()
    return spoken.toList()
  }

  private fun hangInVoiceList() = hangIn("getVoices") { getAvailableVoices("", it) }.second

  private fun recover(latch: CountDownLatch) {
    TextToSpeech.hangs.clear()
    latch.countDown()
    waitUntil { "1 shutdown" in TextToSpeech.calls }
  }

  /** Runs [block] while the module's worker waits for the lock that events are sent under. */
  private fun whileEventsWait(cause: () -> Unit, block: () -> Unit) {
    val lock = RNSpeechModule::class.java.getDeclaredField("osFocusLock")
      .apply { isAccessible = true }.get(module)!!
    synchronized(lock) {
      cause()
      waitUntil {
        Thread.getAllStackTraces().any { (thread, stack) ->
          thread.state == Thread.State.BLOCKED &&
            stack.any { it.className.startsWith(RNSpeechModule::class.java.name) }
        }
      }
      block()
    }
  }

  @Test
  fun theTimeLimitEndsWhatIsQueuedThoughTheEngineStaysSilent() {
    val speaks = playThree()
    hangInVoiceList()
    Handler.advance(26_999)
    assertEquals(emptyList<String>(), ends())
    Handler.advance(1)
    assertEquals(stopped(speaks), ends())
    assertNull(AudioManager.holder)
  }

  @Test
  fun anEngineThatRecoversAfterTheTimeLimitReportsNothingMore() {
    val speaks = playThree()
    val latch = hangInVoiceList()
    finish()
    Handler.advance(27_000)
    recover(latch)
    val next = speak("d")
    waitUntil { TextToSpeech.instances.size == 2 }
    playOut()
    assertEquals(stopped(speaks) + "onFinish ${id(next)}", ends())
    assertEquals("d", TextToSpeech.heard.last())
  }

  @Test
  fun theTimeLimitEndsPausedUtterancesToo() {
    val speaks = playThree()
    call { pause(it) }
    playOut()
    hangInVoiceList()
    Handler.advance(27_000)
    assertEquals(stopped(speaks), ends())
  }

  @Test
  fun aSpeakThatHangsIsRejectedAndSendsNoEvent() {
    val (hung, latch) = hangInSpeak("a")
    Handler.advance(27_000)
    recover(latch)
    assertEquals("reject speech_error: Failed to initialize TTS engine", hung.await())
    assertEquals(emptyList<String>(), events())
  }

  @Test
  fun aSpeakThatReturnsAtTheTimeLimitIsRejectedAndSendsNoEvent() {
    val (hung, latch) = hangInSpeak("a")
    TextToSpeech.hangs.clear()
    whileEventsWait(latch::countDown) { Handler.advance(27_000) }
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals("reject speech_error: Failed to initialize TTS engine", hung.await())
    assertEquals(emptyList<String>(), events())
  }

  /** The engine answers after the limit has dropped "a", but before JavaScript gets the rejection. */
  @Test
  fun aSpeakThatReturnsBeforeItsRejectionDoesNotResolve() {
    val latch = CountDownLatch(1)
    TextToSpeech.hangs["speak a"] = latch
    val settlements = CopyOnWriteArrayList<String>()
    val promise = Proxy.newProxyInstance(
      Promise::class.java.classLoader, arrayOf(Promise::class.java)
    ) { _, method, _ ->
      if (method.name == "reject") recover(latch)
      settlements += method.name
      null
    } as Promise
    module.speakWithOptions("a", ducking, promise)
    waitUntil { "1 speak a" in TextToSpeech.calls }
    Handler.advance(27_000)
    assertEquals(listOf("reject"), settlements)
  }

  @Test
  fun aSpeakThatResolvesAtTheTimeLimitDoesSoBeforeItsEnd() {
    lateinit var limit: Thread
    val speak = Result {
      limit = thread { Handler.advance(27_000) }
      waitUntil { limit.state == Thread.State.BLOCKED || !limit.isAlive }
    }
    spoken += speak
    module.speakWithOptions("a", ducking, speak.promise)
    val id = id(speak)
    limit.join()
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(emptyList<String>(), speak.eventsBefore)
    assertEquals(listOf("onStopped $id"), events())
  }

  @Test
  fun anEndReportedAtTheTimeLimitIsSentOnce() {
    val speaks = playThree()
    engine.synthesize()
    engine.play()
    whileEventsWait({ engine.deliver() }) {
      call { getAvailableVoices("", it) }
      Handler.advance(27_000)
    }
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(stopped(speaks), ends())
    assertTrue("1 speak b" !in TextToSpeech.calls)
  }

  @Test
  fun aStartReportedAtTheTimeLimitIsNotSentAfterTheEnd() {
    speak("a")
    ready()
    engine.synthesize()
    engine.play()
    whileEventsWait({ engine.deliver() }) {
      call { getAvailableVoices("", it) }
      Handler.advance(27_000)
    }
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(stopped(spoken), events())
  }

  @Test
  fun aProgressReportedAtTheTimeLimitIsNotSentAfterTheEnd() {
    play("a")
    whileEventsWait({ engine.listener.onRangeStart(engine.lastUtteranceId, 0, 1, 0) }) {
      call { getAvailableVoices("", it) }
      Handler.advance(27_000)
    }
    waitUntil { "1 shutdown" in TextToSpeech.calls }
    assertEquals(listOf("onStart ${id(spoken[0])}") + stopped(spoken), events())
  }

  /** The engine died with "a"; the start of "b" shows it, and the next call hangs. */
  @Test
  fun aLostUtteranceEndsBeforeTheNextCall() {
    play("a")
    engine.crash()
    speak("b")
    ready()
    engine.synthesize()
    engine.play()
    val first = hangInVoiceList()
    engine.deliver()
    TextToSpeech.hangs["getVoices"] = CountDownLatch(1)
    call { getAvailableVoices("", it) }
    first.countDown()
    waitUntil { TextToSpeech.calls.count { it.endsWith("getVoices") } == 2 }
    assertEquals(listOf("onError ${id(spoken[0])}"), ends())
  }

  @Test
  fun setEngineEndsWhatIsQueued() {
    val speaks = playThree()
    call { setEngine("other", it) }
    waitUntil { TextToSpeech.instances.size == 2 }
    playOut()
    assertEquals(stopped(speaks), ends())
    assertNull(AudioManager.holder)
  }

  private fun aDropWhilePausedLeavesNoHold(drop: () -> Unit) {
    playThree()
    call { pause(it) }
    playOut()
    drop()
    speak("d")
    playOut()
    assertEquals("d", TextToSpeech.heard.last())
  }

  @Test
  fun theTimeLimitLeavesNoHold() = aDropWhilePausedLeavesNoHold {
    val latch = hangInVoiceList()
    Handler.advance(27_000)
    recover(latch)
    call { getEngines(it) }
    waitUntil { TextToSpeech.instances.size == 2 }
  }

  @Test
  fun setEngineLeavesNoHold() = aDropWhilePausedLeavesNoHold {
    call { setEngine("other", it) }
    waitUntil { TextToSpeech.instances.size == 2 }
  }

  @Test
  fun aPermanentFocusLossLeavesNoHold() = aDropWhilePausedLeavesNoHold {
    changeFocus(AudioManager.AUDIOFOCUS_LOSS)
  }

  @Test
  fun setEngineEndsWhatIsQueuedAtTheTimeLimitWhenTheOldEngineHangs() {
    val speaks = playThree()
    hangInVoiceList()
    val switched = call { setEngine("other", it) }
    Handler.advance(27_000)
    assertTrue(switched.await().startsWith("reject"))
    assertEquals(stopped(speaks), ends())
  }

  @Test
  fun aPermanentFocusLossEndsWhatIsQueued() {
    val speaks = playThree()
    changeFocus(AudioManager.AUDIOFOCUS_LOSS)
    playOut()
    assertEquals(stopped(speaks), ends())
  }

  @Test
  fun aFocusLossEndsWhatIsQueuedWhenSpeechCannotBePaused() {
    supportPausing(false)
    val speaks = playThree()
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    playOut()
    assertEquals(stopped(speaks), ends())
  }

  @Test
  fun stopReportsOnlyTheUtteranceThatPlays() {
    val speaks = playThree()
    call { stop(it) }
    playOut()
    assertEquals(stopped(speaks.take(1)), ends())
  }

  @Test
  fun invalidateReportsNothing() {
    playThree()
    val latch = hangInVoiceList()
    module.invalidate()
    Handler.advance(27_000)
    recover(latch)
    assertEquals(emptyList<String>(), ends())
  }
}
