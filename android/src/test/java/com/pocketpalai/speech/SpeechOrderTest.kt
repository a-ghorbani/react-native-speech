package com.pocketpalai.speech

import android.media.AudioManager
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeech.Outcome
import com.facebook.react.bridge.JavaOnlyMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch

/** What is heard, and which events are sent, however the engine and the module interleave. */
class SpeechOrderTest : SpeechModuleTest() {
  private val heard get() = TextToSpeech.heard
  private val events get() = NativeSpeechSpec.events

  @Before
  fun start() {
    supportPausing()
  }

  private fun hangInVoiceList() = hangIn("getVoices") { getAvailableVoices("", it) }.second

  /** The engine already holds [b] when it starts to play [a]. */
  private fun playWithNextInEngine(a: String, b: String) {
    speak(a)
    speak(b)
    ready()
    assertEquals(listOf("1 speak $a", "1 speak $b"), TextToSpeech.calls)
    engine.synthesize()
    engine.play()
    engine.deliver()
    ready()
  }

  /** The engine is connected and busy with a voice; nothing was spoken yet. */
  private fun loadVoice() {
    TextToSpeech.loadsVoices = true
    ready()
    TextToSpeech.loadsVoices = false
    engine.synthesize()
    assertTrue(engine.isSpeaking)
  }

  @Test
  fun utterancesPlayInOrderWhenOneEndsBehindASlowVoiceList() {
    ready()
    play("a")
    speak("b")
    speak("c")
    val latch = hangInVoiceList()
    speak("d")
    finish()
    assertFalse(engine.isSpeaking)
    latch.countDown()
    playOut()
    assertEquals(listOf("a", "b", "c", "d"), heard)
  }

  @Test
  fun anUtteranceSubmittedAfterOneEndedPlaysAfterTheOneThatWaited() {
    ready()
    play("a")
    speak("b")
    ready()
    finish()
    speak("c")
    playOut()
    assertEquals(listOf("a", "b", "c"), heard)
  }

  @Test
  fun theFirstUtterancePlaysWhileTheEngineLoadsAVoice() {
    loadVoice()
    speak("a")
    playOut()
    assertEquals(listOf("a"), heard)
    assertEquals(listOf("onStart", "onFinish"), events)
  }

  @Test
  fun anUtteranceRightAfterStopPlays() {
    ready()
    play("a")
    call { stop(it) }
    speak("b")
    ready()
    assertTrue("1 speak b" in TextToSpeech.calls)
    playOut()
    assertEquals(listOf("a (cut)", "b"), heard)
    assertEquals(listOf("onStart", "onStopped", "onStart", "onFinish"), events)
  }

  @Test
  fun aRefusedUtteranceIsAnErrorAfterItsPromiseAndReleasesFocus() {
    TextToSpeech.outcomes["a"] = Outcome.REFUSED
    ready()
    val refused = speak("a")
    playOut()
    assertTrue(refused.await().startsWith("resolve"))
    assertEquals(emptyList<String>(), refused.eventsBefore)
    assertEquals(listOf("onError"), events)
    assertNotNull(AudioManager.holder)
    Handler.advance(5_000)
    assertNull(AudioManager.holder)

    speak("b")
    playOut()
    assertEquals(listOf("b"), heard)
  }

  @Test
  fun utterancesThatDoNotReachTheEngineAreErrors() {
    ready()
    engine.disconnect()
    speak("a")
    speak("b")
    playOut()
    assertEquals(listOf("onError", "onError"), events)
    assertEquals("resolve false", call { isSpeaking(it) }.await())
    Handler.advance(5_000)
    assertNull(AudioManager.holder)
  }

  @Test
  fun aRefusedUtteranceDoesNotHoldUpTheNext() {
    TextToSpeech.outcomes["b"] = Outcome.REFUSED
    ready()
    play("a")
    speak("b")
    speak("c")
    playOut()
    assertEquals(listOf("a", "c"), heard)
    assertEquals(listOf("onStart", "onFinish", "onError", "onStart", "onFinish").sorted(), events.sorted())
  }

  /** [outcome] of the next utterance is reported while the first one still plays. */
  private fun theFirstUtterancePlaysOnAndCanBeStopped(outcome: Outcome, event: String) {
    TextToSpeech.outcomes["b"] = outcome
    ready()
    playWithNextInEngine("a", "b")
    repeat(3) { engine.synthesize() }
    assertTrue(engine.deliver())
    ready()
    assertEquals(listOf("onStart", event), events)
    Handler.advance(5_000)
    assertNotNull(AudioManager.holder)

    call { stop(it) }
    playOut()
    assertEquals(listOf("a (cut)"), heard)
  }

  @Test
  fun anErrorBeforePlaybackDoesNotEndTheUtterancePlaying() =
    theFirstUtterancePlaysOnAndCanBeStopped(Outcome.FAILS_BEFORE_PLAYBACK, "onError")

  @Test
  fun anErrorInQueuedAudioDoesNotEndTheUtterancePlaying() =
    theFirstUtterancePlaysOnAndCanBeStopped(Outcome.FAILS_IN_PLAYBACK, "onError")

  @Test
  fun anEmptyUtteranceDoesNotEndTheUtterancePlaying() =
    theFirstUtterancePlaysOnAndCanBeStopped(Outcome.IS_EMPTY, "onFinish")

  @Test
  fun stopSilencesEverythingTheEngineHolds() {
    ready()
    playWithNextInEngine("a", "b")
    call { stop(it) }
    playOut()
    assertEquals(listOf("a (cut)"), heard)
    speak("c")
    playOut()
    assertEquals(listOf("a (cut)", "c"), heard)
  }

  @Test
  fun speechGoesOnAfterAnotherAppFlushesTheEngine() {
    ready()
    play("a")
    speak("b")
    speak("c")
    ready()
    engine.flushByAnotherApp()
    playOut()
    assertEquals(listOf("a (cut)", "b", "c"), heard)
    assertEquals(
      listOf("onStart", "onStopped", "onStart", "onFinish", "onStart", "onFinish"), events
    )
  }

  @Test
  fun speechGoesOnInOrderAfterTheEngineDied() {
    ready()
    play("a")
    speak("b")
    ready()
    engine.crash()
    speak("c")
    playOut()
    assertEquals(listOf("b", "c"), heard)
    assertEquals(
      listOf("onStart", "onStart", "onError", "onFinish", "onStart", "onFinish"), events
    )
    Handler.advance(5_000)
    assertNull(AudioManager.holder)
  }

  private fun pauseWhileTheVoiceLoadsThenResume(vararg texts: String) {
    loadVoice()
    texts.forEach { speak(it) }
    assertEquals("resolve true", call { pause(it) }.await())
    assertEquals(emptyList<String>(), events)
    playOut()
    assertEquals(listOf("onPause"), events)
    assertEquals("resolve true", call { resume(it) }.await())
    playOut()
    assertEquals(texts.toList(), heard)
    assertEquals(listOf("onPause") + texts.flatMap { listOf("onStart", "onFinish") }, events)
  }

  @Test
  fun anUtterancePausedWhileTheVoiceLoadsPlaysAfterResume() =
    pauseWhileTheVoiceLoadsThenResume("a")

  @Test
  fun twoUtterancesPausedWhileTheVoiceLoadsPlayInOrderAfterResume() =
    pauseWhileTheVoiceLoadsThenResume("a", "b")

  @Test
  fun aPausedUtteranceGoesOnWhereItWasAndTheNextOneStartsNormally() {
    ready()
    play("one two")
    speak("b")
    engine.listener.onRangeStart(engine.lastUtteranceId, 4, 7, 0)
    call { pause(it) }
    playOut()
    call { resume(it) }
    playOut()
    assertEquals(listOf("one two (cut)", "two", "b"), heard)
    assertEquals(
      listOf("onStart", "onProgress", "onPause", "onResume", "onFinish", "onStart", "onFinish"),
      events
    )
  }

  @Test
  fun pauseIsReportedOnceWhenTheEngineHasStoppedEverything() {
    ready()
    playWithNextInEngine("a", "b")
    engine.synthesize()
    engine.synthesize()
    events.clear()
    assertEquals("resolve true", call { pause(it) }.await())
    engine.deliver()
    ready()
    assertEquals(emptyList<String>(), events)
    playOut()
    assertEquals(listOf("onPause"), events)
    call { resume(it) }
    playOut()
    assertEquals(listOf("a (cut)", "a", "b"), heard)
  }

  @Test
  fun pauseIsReportedForTheNextUtteranceWhenThePlayingOneStillEnds() {
    ready()
    speak("a")
    ready()
    val playing = engine.lastUtteranceId
    speak("b")
    ready()
    engine.synthesize()
    engine.play()
    engine.deliver()
    repeat(2) { engine.synthesize() }
    call { pause(it) }.await()
    engine.deliver()
    engine.listener.onDone(playing)
    ready()
    assertEquals(listOf("onStart", "onFinish", "onPause"), events)
  }

  @Test
  fun aPausedUtteranceReleasesFocusAfterTheGrace() {
    ready()
    play("a")
    call { pause(it) }
    playOut()
    Handler.advance(4_999)
    assertNotNull(AudioManager.holder)
    Handler.advance(1)
    assertNull(AudioManager.holder)
  }

  /** "a" plays, but the module has not handled its onStart yet. */
  private fun startUnnoticed() {
    ready()
    speak("a")
    ready()
    engine.synthesize()
    engine.play()
  }

  @Test
  fun aStartReportedAfterPauseDoesNotKeepFocus() {
    startUnnoticed()
    call { pause(it) }.await()
    playOut()
    assertEquals(listOf("onStart", "onPause"), events)
    Handler.advance(5_000)
    assertNull(AudioManager.holder)
  }

  @Test
  fun aStartReportedAfterAFocusLossDoesNotKeepFocusOnceItIsBack() {
    startUnnoticed()
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    playOut()
    Handler.advance(5_000)
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    assertNull(AudioManager.holder)
  }

  @Test
  fun theOnlyUtteranceGoesOnAfterAFocusLoss() {
    ready()
    play("a")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    playOut()
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    ready()
    assertEquals("resolve true", call { resume(it) }.await())
    playOut()
    assertEquals(listOf("a (cut)", "a"), heard)
  }

  @Test
  fun stopWhilePausedReportsThePausedUtterance() {
    ready()
    play("a")
    call { pause(it) }
    playOut()
    call { stop(it) }
    playOut()
    assertEquals(listOf("onStart", "onPause", "onStopped"), events)
  }

  @Test
  fun eventsCarryTheIdThatSpeakResolvedWith() {
    ready()
    val results = listOf(speak("a"), call { speak("b", it) }.also { spoken += it })
    playOut()
    val (a, b) = results.map { it.await().substringAfter("resolve ") }
    assertEquals(
      listOf("onStart $a", "onFinish $a", "onStart $b", "onFinish $b"),
      NativeSpeechSpec.utteranceEvents
    )
  }

  @Test
  fun aPermanentFocusLossStopsSpeech() {
    ready()
    play("a")
    speak("b")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS)
    playOut()
    assertEquals(listOf("a (cut)"), heard)
    assertEquals(listOf("onStart", "onAudioInterruption began", "onStopped", "onStopped"), events)
  }

  @Test
  fun aFocusLossStopsSpeechThatCannotBePaused() {
    supportPausing(false)
    ready()
    play("a")
    speak("b")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    playOut()
    assertEquals(listOf("a (cut)"), heard)
    assertEquals(listOf("onStart", "onAudioInterruption began", "onStopped", "onStopped"), events)
    assertEquals("resolve false", call { isSpeaking(it) }.await())
  }

  @Test
  fun speechQueuedDuringAFocusLossWaitsForResume() {
    ready()
    play("a")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    call { stop(it) }
    speak("b")
    playOut()
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    playOut()
    assertEquals(listOf("a (cut)"), heard)
    assertEquals("resolve true", call { resume(it) }.await())
    playOut()
    assertEquals(listOf("a (cut)", "b"), heard)
  }

  @Test
  fun resumeWithoutFocusKeepsSpeechPaused() {
    ready()
    play("a")
    call { pause(it) }
    playOut()
    Handler.advance(5_000)
    AudioManager.refuses = true
    assertEquals("resolve false", call { resume(it) }.await())
    playOut()
    assertEquals(listOf("a (cut)"), heard)
    AudioManager.refuses = false
    assertEquals("resolve true", call { resume(it) }.await())
    playOut()
    assertEquals(listOf("a (cut)", "a"), heard)
  }

  @Test
  fun theEndOfAFocusLossSuggestsToResumeUnlessTheAppPaused() {
    ready()
    play("a")
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    playOut()
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    assertTrue(NativeSpeechSpec.shouldResume)
    call { resume(it) }
    playOut()

    play("b")
    call { pause(it) }.await()
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    assertFalse(NativeSpeechSpec.shouldResume)
  }

  @Test
  fun anUtterancePausedTwiceGoesOnWhereItWasEachTime() {
    ready()
    play("one two three")
    repeat(2) {
      engine.listener.onRangeStart(engine.lastUtteranceId, 4, 7, 0)
      call { pause(it) }
      playOut()
      call { resume(it) }
      ready()
      engine.synthesize()
      engine.play()
      engine.deliver()
    }
    playOut()
    assertEquals(listOf("one two three (cut)", "two three (cut)", "three"), heard)
  }

  @Test
  fun globalOptionsApplyToLaterUtterancesUntilReset() {
    module.initialize(JavaOnlyMap.of("rate", 1.5))
    speak("a")
    ready()
    module.reset()
    speak("b")
    playOut()
    assertEquals(mapOf("a" to 1.5f, "b" to 0.5f), TextToSpeech.rates.toMap())
  }

  @Test
  fun anUtteranceIsSpokenWithItsOwnOptions() {
    ready()
    speak("a", JavaOnlyMap.of("rate", 1.5))
    speak("b", JavaOnlyMap())
    playOut()
    assertEquals(mapOf("a" to 1.5f, "b" to 0.5f), TextToSpeech.rates.toMap())
  }

  @Test
  fun anUtteranceIsSpokenWithItsOwnVolumeOrElseTheGlobalOne() {
    module.initialize(JavaOnlyMap.of("volume", 0.5))
    speak("a", JavaOnlyMap.of("volume", 0.2))
    speak("b", JavaOnlyMap())
    spoken += call { speak("c", it) }
    speak("d", JavaOnlyMap.of("volume", 3.0))
    speak("e", JavaOnlyMap.of("volume", -1.0))
    playOut()
    assertEquals(listOf("a 0.2", "b 0.5", "c 0.5", "d 1.0", "e 0.0"), TextToSpeech.volumes)
  }

  @Test
  fun aResumedUtteranceKeepsItsVolume() {
    ready()
    speak("one two", JavaOnlyMap.of("volume", 0.2))
    ready()
    engine.synthesize()
    engine.play()
    engine.deliver()
    engine.listener.onRangeStart(engine.lastUtteranceId, 4, 7, 0)
    call { pause(it) }
    playOut()
    call { resume(it) }
    playOut()
    assertEquals(listOf("one two 0.2", "two 0.2"), TextToSpeech.volumes)
  }

  @Test
  fun pauseHoldsTheNextUtteranceWhenThePlayingOneHasJustEnded() {
    ready()
    play("a")
    speak("b")
    val latch = hangInVoiceList()
    val paused = call { pause(it) }
    finish()
    latch.countDown()
    assertEquals("resolve true", paused.await())
    playOut()
    assertEquals(listOf("a"), heard)
    call { resume(it) }
    playOut()
    assertEquals(listOf("a", "b"), heard)
  }

  @Test
  fun pauseAsTheLastUtteranceEndsLeavesNoHold() {
    ready()
    play("a")
    val latch = hangInVoiceList()
    call { pause(it) }
    finish()
    latch.countDown()
    ready()
    speak("b")
    playOut()
    assertEquals(listOf("a", "b"), heard)
  }

  @Test
  fun aFocusLossWhileTheEngineLoadsAVoiceLeavesNoHold() {
    ready()
    play("a")
    finish()
    ready()
    TextToSpeech.loadsVoices = true
    engine.setLanguage(Locale.ENGLISH)
    engine.synthesize()
    assertTrue(engine.isSpeaking)
    changeFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    changeFocus(AudioManager.AUDIOFOCUS_GAIN)
    speak("b")
    TextToSpeech.loadsVoices = false
    playOut()
    assertEquals(listOf("a", "b"), heard)
  }

  @Test
  fun isSpeakingBetweenTwoUtterances() {
    ready()
    play("a")
    speak("b")
    val latch = hangInVoiceList()
    val speaking = call { isSpeaking(it) }
    finish()
    assertFalse(engine.isSpeaking)
    latch.countDown()
    assertEquals("resolve true", speaking.await())
  }

  /**
   * Random calls, engine steps, and engine calls that hold up the module, from a fixed seed. Nothing
   * is heard twice, out of order or after a stop(), nothing after the last stop() is lost, and
   * without a stop() every utterance gets one end.
   */
  @Test
  fun randomInterleavingsKeepTheOrderAndLoseNothing() {
    for (seed in 1..200) {
      tearDown()
      setUp()
      supportPausing()
      runRandomly(Random(seed.toLong()), "seed $seed")
    }
  }

  private fun runRandomly(random: Random, name: String) {
    ready()
    var submitted = 0
    var firstAfterStop = 0
    var heardAtStop = 0
    var latch: CountDownLatch? = null
    fun release() {
      latch?.countDown()
      latch = null
      ready()
    }
    repeat(60) {
      TextToSpeech.loadsVoices = random.nextInt(4) == 0
      when (random.nextInt(12)) {
        0, 1, 2 -> {
          val text = "${submitted++}"
          val outcome = random.nextInt(12)
          if (outcome < 5) TextToSpeech.outcomes[text] = Outcome.values()[outcome]
          speak(text)
        }
        3 -> if (latch == null) latch = hangInVoiceList()
        4 -> release()
        5 -> if (random.nextInt(3) == 0) {
          call { stop(it) }
          firstAfterStop = submitted
          release()
          heardAtStop = heard.size
        }
        6 -> if (latch == null && random.nextInt(2) == 0) {
          call { pause(it) }.await()
          playOut()
          call { resume(it) }
        }
        7, 8 -> engine.synthesize()
        9 -> engine.play()
        else -> engine.deliver()
      }
      if (latch == null) ready()
    }
    release()
    playOut()

    val whole = heard.filter { !it.endsWith("(cut)") }.map { it.toInt() }
    assertEquals("$name: order", whole.sorted().distinct(), whole)
    val expected = (firstAfterStop until submitted).filter {
      TextToSpeech.outcomes.getOrDefault("$it", Outcome.PLAYS) == Outcome.PLAYS
    }
    assertEquals("$name: lost", expected, whole.filter { it >= firstAfterStop })
    val late = heard.drop(heardAtStop).filter { !it.endsWith("(cut)") && it.toInt() < firstAfterStop }
    assertEquals("$name: heard after stop()", emptyList<String>(), late)
    if (firstAfterStop == 0) {
      val ends = events.count { it == "onFinish" || it == "onError" || it == "onStopped" }
      assertEquals("$name: ends", submitted, ends)
    }
    assertEquals("$name: left", "resolve false", call { isSpeaking(it) }.await())
  }
}
