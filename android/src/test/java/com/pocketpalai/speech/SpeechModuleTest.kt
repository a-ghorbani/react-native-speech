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
import org.junit.Before
import org.junit.Rule
import org.junit.rules.Timeout
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch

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

  protected class Result {
    @Volatile var value: String? = null
    /** The events sent before it settled. */
    @Volatile var eventsBefore = emptyList<String>()
    private val settled = CountDownLatch(1)
    val promise = Proxy.newProxyInstance(
      Promise::class.java.classLoader, arrayOf(Promise::class.java)
    ) { _, method, args ->
      eventsBefore = NativeSpeechSpec.events.toList()
      value = "${method.name} ${args.joinToString(": ")}"
      settled.countDown()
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

  @Before
  fun setUp() {
    TextToSpeech.reset()
    Handler.reset()
    AudioManager.holder = null
    NativeSpeechSpec.events.clear()
    module = RNSpeechModule(Context())
  }

  @After
  fun tearDown() {
    TextToSpeech.hangs.values.forEach { it.countDown() }
  }

  /** As on Android 8 and later. */
  protected fun supportPausing() {
    RNSpeechModule::class.java.getDeclaredField("isSupportedPausing")
      .apply { isAccessible = true }.set(module, true)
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
  }

  protected fun speak(text: String, options: ReadableMap = ducking) =
    call { speakWithOptions(text, options, it) }

  /** [text] is playing when this returns. */
  protected fun play(text: String) {
    speak(text)
    ready()
    engine.synthesize()
    engine.play()
    engine.deliver()
    ready()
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
    hangIn("speak $text") { speakWithOptions(text, options, it) }

  protected fun changeFocus(change: Int) = AudioManager.holder!!.onAudioFocusChange(change)
}
