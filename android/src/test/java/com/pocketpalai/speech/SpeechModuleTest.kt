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
import org.junit.Before
import org.junit.Rule
import org.junit.rules.Timeout
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The module against fakes of the framework classes it calls. The test thread is both JavaScript's
 * caller and the main thread: when it waits for the engine, [timeout] fails the test.
 */
abstract class SpeechModuleTest {
  @get:Rule
  val timeout: Timeout = Timeout.seconds(10)

  private class Context : BridgeReactContext(ContextWrapper(null)) {
    override fun getSystemService(name: String): Any = AudioManager()
    override fun getPackageManager() = PackageManager()
  }

  /** The first settlement counts, as in React Native. */
  protected class Result(onSettle: () -> Unit = {}) {
    @Volatile var value: String? = null
    /** The events sent before it settled. */
    @Volatile var eventsBefore = emptyList<String>()
    private val settling = AtomicBoolean()
    private val settled = CountDownLatch(1)
    val promise = Proxy.newProxyInstance(
      Promise::class.java.classLoader, arrayOf(Promise::class.java)
    ) { _, method, args ->
      if (settling.compareAndSet(false, true)) {
        onSettle()
        eventsBefore = NativeSpeechSpec.events.toList()
        value = "${method.name} ${args.joinToString(": ")}"
        settled.countDown()
      }
      null
    } as Promise

    fun await(): String {
      settled.await()
      return value!!
    }
  }

  protected lateinit var module: RNSpeechModule
  protected val engine: TextToSpeech get() = TextToSpeech.instances.last()
  protected val ducking: JavaOnlyMap = JavaOnlyMap.of("ducking", true)
  protected val spoken = mutableListOf<Result>()

  @Before
  fun setUp() {
    TextToSpeech.reset()
    Handler.reset()
    AudioManager.reset()
    NativeSpeechSpec.reset()
    spoken.clear()
    module = RNSpeechModule(Context())
  }

  @After
  fun tearDown() {
    TextToSpeech.hangs.values.forEach { it.countDown() }
    awaitWorker()
    module.invalidate()
    awaitWorker()
    val sent = NativeSpeechSpec.utteranceEvents.map { it.substringAfter(" ") }.toSet()
    val resolved = spoken.map { it.value?.substringAfter("resolve ") }.toSet()
    assertEquals("event ids that no speak() resolved with", emptySet<String>(), sent - resolved)
  }

  /** The fakes are static: what a module does after its test would show up in the next one. */
  protected fun awaitWorker() {
    val worker = field(field(module, "systemTts"), "worker") as Executor
    // A task may have left another one behind the first round.
    repeat(2) {
      val done = CountDownLatch(1)
      worker.execute(done::countDown)
      done.await()
    }
  }

  protected fun field(owner: Any, name: String): Any =
    owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)!!

  /** As on Android 8 and later, or before. */
  protected fun supportPausing(supported: Boolean = true) {
    RNSpeechModule::class.java.getDeclaredField("isSupportedPausing")
      .apply { isAccessible = true }.set(module, supported)
  }

  protected fun waitUntil(condition: () -> Boolean) {
    while (!condition()) Thread.sleep(1)
  }

  protected fun call(method: RNSpeechModule.(Promise) -> Unit) =
    Result().also { module.method(it.promise) }

  /** Also returns once everything the module has asked of the engine so far is done. */
  protected fun ready() {
    val result = call { getEngines(it) }
    if (TextToSpeech.instances.isEmpty()) waitUntil { TextToSpeech.instances.isNotEmpty() }
    if (engine.listener == null) engine.report(TextToSpeech.SUCCESS)
    result.await()
    // A call may have left an event for later, behind the first one.
    call { getEngines(it) }.await()
  }

  protected fun speak(text: String, options: ReadableMap = ducking) =
    call { speakWithOptions(text, options, it) }.also { spoken += it }

  /** [text] is playing when this returns. */
  protected fun play(text: String) {
    speak(text)
    ready()
    engine.synthesize()
    engine.play()
    engine.deliver()
    ready()
  }

  /** The engine does all it can, and the module handles every callback. */
  protected fun playOut() {
    do {
      ready()
    } while (engine.deliver() || engine.synthesize() || engine.play())
  }

  /** The playing utterance ends. */
  protected fun finish() {
    engine.synthesize()
    engine.play()
    engine.deliver()
  }

  /** The engine stops answering in [name]; opening the latch ends the hang. */
  protected fun hangIn(
    name: String, method: RNSpeechModule.(Promise) -> Unit
  ): Pair<Result, CountDownLatch> {
    val latch = CountDownLatch(1)
    TextToSpeech.hangs[name] = latch
    val calls = TextToSpeech.calls.size
    val result = call(method)
    waitUntil { TextToSpeech.calls.drop(calls).any { it.endsWith(name) } }
    return result to latch
  }

  protected fun hangInSpeak(text: String, options: ReadableMap = ducking) =
    hangIn("speak $text") { speakWithOptions(text, options, it) }.also { spoken += it.first }

  protected fun changeFocus(change: Int) = AudioManager.holder!!.onAudioFocusChange(change)
}
