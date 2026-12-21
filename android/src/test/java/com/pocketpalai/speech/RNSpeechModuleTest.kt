package com.pocketpalai.speech

import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.speech.tts.TextToSpeech
import com.facebook.react.bridge.BridgeReactContext
import com.facebook.react.bridge.JavaOnlyMap
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReadableMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * The module against fakes of the framework classes it calls. The test thread is both JavaScript's
 * caller and the main thread: when it waits for the engine, [timeout] fails the test.
 */
class RNSpeechModuleTest {
  @get:Rule
  val timeout: Timeout = Timeout.seconds(10)

  private class Context : BridgeReactContext(ContextWrapper(null)) {
    override fun getSystemService(name: String): Any = AudioManager()
    override fun getPackageManager() = PackageManager()
  }

  private class Result {
    @Volatile var value: String? = null
    val promise = Proxy.newProxyInstance(
      Promise::class.java.classLoader, arrayOf(Promise::class.java)
    ) { _, method, args ->
      value = "${method.name} ${args.joinToString(": ")}"
      null
    } as Promise
  }

  private val module by lazy { RNSpeechModule(Context()) }
  private val engine get() = TextToSpeech.instances.last()
  private val ducking = JavaOnlyMap.of("ducking", true)

  @Before
  fun setUp() {
    TextToSpeech.reset()
    Handler.reset()
    AudioManager.holder = null
    NativeSpeechSpec.events.clear()
  }

  @After
  fun tearDown() {
    TextToSpeech.hangs.values.forEach { it.countDown() }
  }

  private fun waitUntil(condition: () -> Boolean) {
    while (!condition()) Thread.sleep(1)
  }

  private fun call(method: RNSpeechModule.(Promise) -> Unit) = Result().also { module.method(it.promise) }

  /** Also returns once everything the module has asked of the engine so far is done. */
  private fun ready() {
    val result = call { getEngines(it) }
    waitUntil { TextToSpeech.instances.isNotEmpty() }
    if (engine.listener == null) engine.report(TextToSpeech.SUCCESS)
    waitUntil { result.value != null }
  }

  private fun speak(text: String, options: ReadableMap = ducking) =
    call { speakWithOptions(text, options, it) }

  private fun play(text: String) {
    speak(text)
    ready()
    engine.listener.onStart(engine.lastUtteranceId)
    ready()
  }

  /** The engine stops answering in [name]; opening the latch ends the hang. */
  private fun hangIn(name: String, method: RNSpeechModule.(Promise) -> Unit): Pair<Result, CountDownLatch> {
    val latch = CountDownLatch(1)
    TextToSpeech.hangs[name] = latch
    val result = call(method)
    waitUntil { TextToSpeech.calls.any { it.endsWith(name) } }
    return result to latch
  }

  private fun hangInSpeak(text: String, options: ReadableMap = ducking) =
    hangIn("speak $text") { speakWithOptions(text, options, it) }

  private fun changeFocus(change: Int) = AudioManager.holder!!.onAudioFocusChange(change)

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
    RNSpeechModule::class.java.getDeclaredField("isSupportedPausing")
      .apply { isAccessible = true }.set(module, true)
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
    engine.listener.onDone(engine.lastUtteranceId)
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
