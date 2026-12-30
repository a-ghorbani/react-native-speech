package com.pocketpalai.speech

import java.util.UUID
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.speech.tts.Voice
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioAttributes
import android.annotation.SuppressLint
import android.speech.tts.TextToSpeech
import android.util.Base64
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.WritableMap
import com.facebook.react.bridge.ReadableMap
import android.speech.tts.UtteranceProgressListener
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.annotations.ReactModule
import java.nio.ByteBuffer
import java.nio.ByteOrder

@ReactModule(name = RNSpeechModule.NAME)
class RNSpeechModule(reactContext: ReactApplicationContext) :
  NativeSpeechSpec(reactContext), NeuralPcmSink {

  override fun getName(): String {
    return NAME
  }

  override fun getTypedExportedConstants(): MutableMap<String, Any> {
    return mutableMapOf(
      "maxInputLength" to maxInputLength,
      "primaryAbi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: "")
    )
  }

  companion object {
    const val NAME = "RNSpeech"
    private const val DUCKED_VOLUME = 0.2f
    // Covers synthesis and LLM waits between chunks without taking focus again.
    private const val HELD_FOCUS_IDLE_MS = 5000L

    private val defaultOptions: Map<String, Any> = mapOf(
      "rate" to 0.5f,
      "pitch" to 1.0f,
      "volume" to 1.0f,
      "ducking" to false,
      "language" to Locale.getDefault().toLanguageTag()
    )
  }
  // Only the system-speech worker takes it: it is held across engine calls.
  private val queueLock = Any()
  // Main takes it for focus changes and the idle timer: never held across an engine call.
  private val osFocusLock = Any()
  // Set by invalidate(). Guarded by osFocusLock.
  private var osInvalidated = false
  private val mainHandler = Handler(Looper.getMainLooper())
  private val maxInputLength = TextToSpeech.getMaxSpeechInputLength()
  private val isSupportedPausing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

  private lateinit var synthesizer: TextToSpeech
  // Also set while it starts; until it is ready only defaultEngine, which is no engine call, is read.
  @Volatile private var lastCreated: TextToSpeech? = null

  // Every setEngine() that was not refused at once, in order.
  private val requestedEngines = CopyOnWriteArrayList<String>()
  private val selectedEngine: String? get() = requestedEngines.lastOrNull { isListed(it) != false }
  // The one the current instance was created with. Only the worker uses it.
  private var startedEngine: String? = null
  // Known once an instance has been created.
  @Volatile private var cachedEngines: List<TextToSpeech.EngineInfo>? = null

  private val systemTts = SystemTts(
    // The thread ends when idle, so a callback after invalidate() still has a worker to run on.
    worker = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue())
      .apply { allowCoreThreadTimeOut(true) },
    schedule = { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
    create = { onInit ->
      startedEngine = selectedEngine
      TextToSpeech(
        reactApplicationContext,
        { status -> onInit(status == TextToSpeech.SUCCESS) },
        startedEngine
      ).also {
        lastCreated = it
        // Asks the package manager, not the engine. A throw here would leave the instance bound.
        runCatching { it.engines }.onSuccess { engines -> cachedEngines = engines }
      }
    },
    configure = ::configureEngine,
    stopSpeech = ::dropOsSpeech,
    onTimeout = ::onOsSpeechTimeout,
    stop = { it.stop() == TextToSpeech.SUCCESS },
    shutdown = { it.shutdown() },
    frameworkReconnects = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
  )

  private var globalOptions: MutableMap<String, Any> = defaultOptions.toMutableMap()

  @Volatile private var isPaused = false
  // Why OS speech is on hold: the app's pause(), or a focus loss while nothing was playing.
  @Volatile private var pausedByApp = false
  private var heldWhileIdle = false
  private val speechQueue = CopyOnWriteArrayList<SpeechQueueItem>()
  // Its speak() has not settled, so JS does not know its id. Guarded by osFocusLock.
  private var unsettledItem: SpeechQueueItem? = null

  private var isDucking = false

  // Neural Audio Player state
  private var audioTrack: AudioTrack? = null
  // Resolved on completion, stop or replace. Guarded by audioLock.
  private var audioTrackPromise: Promise? = null
  private var isAudioPlayingState = false
  private var isAudioPausedState = false
  private var currentAudioUtteranceId = 0
  private val audioExecutor = Executors.newSingleThreadExecutor()
  private val audioLock = Any()
  // Set by invalidate(); audio tasks already dequeued must not touch the dead runtime.
  @Volatile private var audioInvalidated = false

  private val neuralFocusManager: AudioFocusManager by lazy {
    AudioFocusManager(reactApplicationContext, audioLock).apply {
      listener = { event ->
        when (event) {
          is FocusEvent.LostTransient -> {
            // Pause neural playback on transient loss; leave state so JS can resume.
            audioTrack?.setVolume(1f)
            if (isAudioPlayingState && !isAudioPausedState) {
              try {
                audioTrack?.pause()
                isAudioPausedState = true
                emitOnPause(getAudioEventData())
              } catch (_: Exception) {
                // Ignore - best-effort pause.
              }
            }
            emitOnAudioInterruption(
              Arguments.createMap().apply {
                putString("type", "began")
              }
            )
          }
          is FocusEvent.Lost -> {
            // Permanent loss - stop and abandon.
            stopNeuralPlayback()
            emitOnAudioInterruption(
              Arguments.createMap().apply {
                putString("type", "began")
              }
            )
          }
          is FocusEvent.Duck -> audioTrack?.setVolume(DUCKED_VOLUME)
          is FocusEvent.Unduck -> audioTrack?.setVolume(1f)
          is FocusEvent.Gained -> {
            // Don't auto-resume; let JS decide based on the event.
            emitOnAudioInterruption(
              Arguments.createMap().apply {
                putString("type", "ended")
                putBoolean("shouldResume", true)
              }
            )
          }
        }
      }
    }
  }

  private val idleFocusRelease = IdleFocusRelease(
    audioLock,
    HELD_FOCUS_IDLE_MS,
    { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
    { neuralFocusManager.abandonFocus() }
  )

  // OS speech (TextToSpeech) holds focus only with `ducking`, for the whole queue: released
  // HELD_FOCUS_IDLE_MS after it goes idle, so other audio does not swell between utterances.
  // Listener and timer run under osFocusLock; what they do to the speech goes to the worker.
  private val osFocusManager: AudioFocusManager by lazy {
    AudioFocusManager(reactApplicationContext, osFocusLock).apply {
      listener = { event ->
        if (!osInvalidated) when (event) {
          is FocusEvent.LostTransient -> {
            systemTts.post(::pauseOsSpeech)
            emitOnAudioInterruption(Arguments.createMap().apply { putString("type", "began") })
          }
          is FocusEvent.Lost -> {
            systemTts.post(::dropOsSpeech)
            emitOnAudioInterruption(Arguments.createMap().apply { putString("type", "began") })
          }
          is FocusEvent.Gained -> {
            // A hold with nothing queued during it has nothing to resume: lift it.
            systemTts.post {
              if (heldWhileIdle && speechQueue.none { it.status == SpeechStatus.PENDING }) {
                isPaused = false
              }
              heldWhileIdle = false
            }
            // Don't auto-resume; let JS decide based on the event. Speech the app paused stays paused.
            emitOnAudioInterruption(
              Arguments.createMap().apply {
                putString("type", "ended")
                putBoolean("shouldResume", !pausedByApp)
              }
            )
          }
          // TextToSpeech sets the volume per utterance; keep playing.
          is FocusEvent.Duck, is FocusEvent.Unduck -> Unit
        }
      }
    }
  }

  private val osIdleFocusRelease = IdleFocusRelease(
    osFocusLock,
    HELD_FOCUS_IDLE_MS,
    { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
    { osFocusManager.abandonFocus() }
  )

  /**
   * With `ducking`, before OS speech is queued. While on hold the current request waits for the
   * regain; during a loss (also after a stop() during it) what is queued is held until [resume].
   */
  private fun holdOsFocus() {
    synchronized(osFocusLock) {
      if (osFocusManager.isLost && !isPaused) {
        isPaused = true
        heldWhileIdle = true
      }
      if (isPaused || osFocusManager.isLost) return
      osIdleFocusRelease.cancel()
      osFocusManager.requestFocus()
    }
  }

  /**
   * Holds OS speech for a transient focus loss (a call, an alarm): what plays pauses at its
   * position, and nothing queued during the loss starts until [resume]. Focus is released after the
   * idle grace if speech is not resumed.
   */
  private fun pauseOsSpeech() {
    synchronized(queueLock) {
      osIdleFocusRelease.arm()
      // Speech queued since the loss may already be on hold behind what still plays.
      if (isPaused && !heldWhileIdle) return
      if (!isSupportedPausing) {
        // Before Android 8 TextToSpeech cannot pause: stop rather than talk over the call.
        dropOsSpeech()
        return
      }
      val active = isSpeechLeft()
      isPaused = true
      heldWhileIdle = !active
      if (active) synthesizer.stop()
    }
  }

  /** React Native frees its side of the module after invalidate(): an event emitted later may crash. */
  private inline fun emitOsEvent(emit: () -> Unit) {
    synchronized(osFocusLock) {
      if (!osInvalidated) emit()
    }
  }

  /**
   * The app's stop(): drops the queue and reports only the current utterance, since JS has settled
   * the others. Releases focus (after the regain, during a transient loss).
   */
  private fun stopOsSpeech() {
    if (isPaused || isSpeechLeft()) {
      synthesizer.stop()
      synchronized(queueLock) {
        speechQueue.firstOrNull { it.status != SpeechStatus.PENDING }
          ?.let { item -> endItem(item) { emitOnStopped(it) } }
        resetQueueState()
      }
    }
    releaseOsFocus()
  }

  /** Our own stop: JS does not expect it, so every utterance gets its end. */
  private fun dropOsSpeech() {
    if (isPaused || isSpeechLeft()) synthesizer.stop()
    endAllItems()
    resetQueueState()
    releaseOsFocus()
  }

  /** On main, while the worker may still wait for the engine: takes no lock it holds meanwhile. */
  private fun onOsSpeechTimeout() {
    synchronized(osFocusLock) {
      releaseOsFocus()
      // Its speak() is rejected instead.
      unsettledItem?.let { speechQueue.remove(it) }
      unsettledItem = null
      endAllItems()
    }
  }

  private fun endAllItems() = speechQueue.forEach { item -> endItem(item) { emitOnStopped(it) } }

  /** Whoever takes an item out of the queue sends its end, so it has exactly one, and it is the last. */
  private inline fun endItem(item: SpeechQueueItem, emit: (ReadableMap) -> Unit) {
    emitOsEvent {
      if (speechQueue.remove(item)) emit(getEventData(item.utteranceId))
    }
  }

  private inline fun emitWhileQueued(item: SpeechQueueItem, emit: (ReadableMap) -> Unit) {
    emitOsEvent {
      if (item in speechQueue) emit(getEventData(item.utteranceId))
    }
  }

  private fun releaseOsFocus() {
    synchronized(osFocusLock) {
      osIdleFocusRelease.cancel()
      osFocusManager.abandonFocus()
    }
  }

  init {
    // Touch the lazy manager so the listener is installed up front.
    neuralFocusManager
  }

  private fun getSpeechParams(options: Map<String, Any>): Bundle {
    val params = Bundle()
    val volume = ((options["volume"] ?: globalOptions["volume"]) as? Number)?.toFloat() ?: 1.0f
    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
    return params
  }

  private fun getEventData(utteranceId: String): ReadableMap {
    return Arguments.createMap().apply {
      putInt("id", utteranceId.hashCode())
    }
  }

  private fun getVoiceItem(voice: Voice): ReadableMap {
    val quality = if (voice.quality > Voice.QUALITY_NORMAL) "Enhanced" else "Default"
    return Arguments.createMap().apply {
      putString("quality", quality)
      putString("name", voice.name)
      putString("identifier", voice.name)
      putString("language", voice.locale.toLanguageTag())
      putBoolean("networkConnectionRequired", voice.isNetworkConnectionRequired)
      putBoolean(
        "notInstalled",
        voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
      )
    }
  }

  private fun getUniqueID(): String {
    return UUID.randomUUID().toString()
  }

  private fun resetQueueState() {
    synchronized(queueLock) {
      speechQueue.clear()
      isPaused = false
      pausedByApp = false
      heldWhileIdle = false
    }
  }

  private fun configureEngine(engine: TextToSpeech) {
    synthesizer = engine
    // Not listed: Android has started the default engine instead. That will do, unless the app chose
    // another one before.
    selectedEngine?.let {
      if (it != startedEngine) {
        systemTts.restart()
        return
      }
    }
    synthesizer.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String) {
        systemTts.post {
          speechQueue.find { it.utteranceId == utteranceId }?.let { item ->
            // A hold has armed it, and nothing would arm it again.
            if (!isPaused) osIdleFocusRelease.cancel()
            if (item.offset > 0) {
              emitWhileQueued(item) { emitOnResume(it) }
            } else {
              emitWhileQueued(item) { emitOnStart(it) }
            }
            // Playback is in order: what the engine had before this one ended without a report.
            speechQueue.takeWhile { it !== item }
              .filter { it.status == SpeechStatus.SPEAKING }
              .forEach(::failItem)
          }
        }
      }
      override fun onDone(utteranceId: String) {
        systemTts.post {
          speechQueue.find { it.utteranceId == utteranceId }?.let { item ->
            finishItem(item) { emitOnFinish(it) }
          }
        }
      }
      override fun onError(utteranceId: String) {
        systemTts.post {
          speechQueue.find { it.utteranceId == utteranceId }?.let { item ->
            finishItem(item) { emitOnError(it) }
          }
        }
      }
      override fun onStop(utteranceId: String, interrupted: Boolean) {
        systemTts.post {
          speechQueue.find { it.utteranceId == utteranceId }?.let { item ->
            if (isPaused) {
              item.status = SpeechStatus.PAUSED
              reportPause()
            } else {
              // Not our stop(), which clears the queue: another app flushed the engine.
              finishItem(item) { emitOnStopped(it) }
            }
          }
        }
      }
      override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
        systemTts.post {
          speechQueue.find { it.utteranceId == utteranceId }?.let { item ->
            item.position = item.offset + start
            val data = Arguments.createMap().apply {
              putInt("id", utteranceId.hashCode())
              putInt("length", end - start)
              putInt("location", item.position)
            }
            emitOsEvent { if (item in speechQueue) emitOnProgress(data) }
          }
        }
      }
    })
    applyGlobalOptions()
  }

  private fun ensureInitialized(
    promise: Promise,
    speaks: Boolean = false,
    operation: () -> Unit
  ) {
    systemTts.submit(
      SystemTts.Call(speaks, operation) { promise.reject("speech_error", it) }
    )
  }

  /** No OS speech is queued, playing or on hold, so stop, pause and resume need no engine. */
  private fun isOsSpeechIdle(): Boolean =
    !systemTts.hasUnfinishedSpeech && (systemTts.engine == null || !isPaused && !isSpeechLeft())

  private fun applyGlobalOptions() {
    globalOptions["language"]?.let {
      val locale = Locale.forLanguageTag(it as String)
      synthesizer.setLanguage(locale)
    }
    globalOptions["pitch"]?.let {
      synthesizer.setPitch(it as Float)
    }
    globalOptions["rate"]?.let {
      synthesizer.setSpeechRate(it as Float)
    }
    globalOptions["voice"]?.let { voiceId ->
      synthesizer.voices?.forEach { voice ->
        if (voice.name == voiceId) {
          synthesizer.voice = voice
          return@forEach
        }
      }
    }
  }

  private fun applyOptions(options: Map<String, Any>) {
    val tempOptions = globalOptions.toMutableMap().apply {
      putAll(options)
    }
    tempOptions["language"]?.let {
      val locale = Locale.forLanguageTag(it as String)
      synthesizer.setLanguage(locale)
    }
    tempOptions["pitch"]?.let {
      synthesizer.setPitch(it as Float)
    }
    tempOptions["rate"]?.let {
      synthesizer.setSpeechRate(it as Float)
    }
    tempOptions["voice"]?.let { voiceId ->
      synthesizer.voices?.forEach { voice ->
        if (voice.name == voiceId) {
          synthesizer.voice = voice
          return@forEach
        }
      }
    }
  }

  private fun getValidatedOptions(options: ReadableMap): Map<String, Any> {
    val validated = globalOptions.toMutableMap()

    if (options.hasKey("ducking")) {
      validated["ducking"] = options.getBoolean("ducking")
    }
    if (options.hasKey("voice")) {
      options.getString("voice")?.let { validated["voice"] = it }
    }
    if (options.hasKey("language")) {
      validated["language"] = options.getString("language")
        ?: Locale.getDefault().toLanguageTag()
    }
    if (options.hasKey("pitch")) {
      validated["pitch"] = options.getDouble("pitch").toFloat().coerceIn(0.1f, 2.0f)
    }
    if (options.hasKey("volume")) {
      validated["volume"] = options.getDouble("volume").toFloat().coerceIn(0f, 1.0f)
    }
    if (options.hasKey("rate")) {
      validated["rate"] = options.getDouble("rate").toFloat().coerceIn(0.1f, 2.0f)
    }
    return validated
  }

  /**
   * Only [item] is over: the engine reports an error or an empty utterance at once, while an earlier
   * one still plays.
   */
  private inline fun finishItem(item: SpeechQueueItem, emit: (ReadableMap) -> Unit) {
    synchronized(queueLock) {
      endItem(item, emit)
      if (!isSpeechLeft()) {
        // A hold with nothing left to resume would hold the next speak() for good.
        isPaused = false
        pausedByApp = false
        heldWhileIdle = false
      }
      speakNextItem()
      if (isPaused) reportPause()
    }
  }

  /** The engine refused [item] or lost it. After a refusal it may report the same error too. */
  private fun failItem(item: SpeechQueueItem) {
    synchronized(osFocusLock) {
      if (item === unsettledItem) {
        speechQueue.remove(item)
        item.status = SpeechStatus.ERROR
      } else {
        endItem(item) { emitOnError(it) }
      }
    }
  }

  private fun reportPause() {
    if (speechQueue.any { it.status == SpeechStatus.SPEAKING }) return
    speechQueue.firstOrNull { it.status == SpeechStatus.PAUSED }
      ?.let { item -> emitWhileQueued(item) { emitOnPause(it) } }
  }

  private fun isSpeechLeft(): Boolean = speechQueue.isNotEmpty()

  /**
   * Gives the engine the first item it does not have yet. Always the first, and SPEAKING from here
   * on: a callback may still be waiting for the worker, and the engine's own queue keeps this order.
   */
  private fun speakNextItem() {
    synchronized(queueLock) {
      if (isPaused) return
      while (true) {
        val item = speechQueue.firstOrNull {
          it.status == SpeechStatus.PENDING || it.status == SpeechStatus.PAUSED
        } ?: break
        item.offset = item.position
        item.status = SpeechStatus.SPEAKING
        applyOptions(item.options)
        val text = item.text.substring(item.offset)
        val result = synthesizer.speak(text, TextToSpeech.QUEUE_ADD, getSpeechParams(item.options), item.utteranceId)
        if (result == TextToSpeech.SUCCESS) break
        failItem(item)
      }
      if (speechQueue.none { it.status == SpeechStatus.PENDING }) applyGlobalOptions()
      if (!isSpeechLeft()) osIdleFocusRelease.arm()
    }
  }

  /** Queues [item] and settles its speak(), unless the time limit has: then the call is rejected. */
  private fun enqueue(item: SpeechQueueItem, promise: Promise) {
    synchronized(osFocusLock) { unsettledItem = item }
    synchronized(queueLock) {
      speechQueue.add(item)
      // Our own state decides: isSpeaking is also true while the engine loads a voice, just after
      // stop(), and for other apps. It only tells that an engine which died has lost what it had.
      if (speechQueue.none { it.status == SpeechStatus.SPEAKING } || !synthesizer.isSpeaking) {
        speakNextItem()
      }
    }
    synchronized(osFocusLock) {
      if (item !== unsettledItem) return
      unsettledItem = null
      // The id its onStart/onFinish/onStopped/onError events carry.
      promise.resolve(item.utteranceId.hashCode())
      if (item.status == SpeechStatus.ERROR) {
        emitOsEvent { emitOnError(getEventData(item.utteranceId)) }
      }
    }
  }

  override fun initialize(options: ReadableMap) {
    // Every utterance applies them before it speaks.
    systemTts.post { globalOptions = getValidatedOptions(options).toMutableMap() }
  }

  override fun reset() {
    systemTts.post { globalOptions = defaultOptions.toMutableMap() }
  }

  override fun getAvailableVoices(language: String?, promise: Promise) {
    ensureInitialized(promise) {
      val voicesArray = Arguments.createArray()
      val voices = synthesizer.voices

      if (voices == null) {
        promise.resolve(voicesArray)
        return@ensureInitialized
      }
      // Treat empty string as null (no language filter)
      if (language != null && language.isNotEmpty()) {
        val lowercaseLanguage = language.lowercase()
        voices.forEach { voice ->
          val voiceLanguage = voice.locale.toLanguageTag().lowercase()
          if (voiceLanguage.startsWith(lowercaseLanguage)) {
            voicesArray.pushMap(getVoiceItem(voice))
          }
        }
      } else {
        voices.forEach { voice ->
          voicesArray.pushMap(getVoiceItem(voice))
        }
      }
      promise.resolve(voicesArray)
    }
  }

  override fun isSpeaking(promise: Promise) {
    if (isOsSpeechIdle()) {
      promise.resolve(false)
      return
    }
    ensureInitialized(promise) {
      // Between two utterances the engine is silent, but the next one is waiting.
      promise.resolve(
        synthesizer.isSpeaking || isPaused || speechQueue.any { it.status == SpeechStatus.PENDING }
      )
    }
  }

  override fun stop(promise: Promise) {
    // Now, not behind a call that may hang.
    releaseOsFocus()
    if (isOsSpeechIdle()) {
      promise.resolve(null)
      return
    }
    ensureInitialized(promise) {
      stopOsSpeech()
      promise.resolve(null)
    }
  }

  override fun pause(promise: Promise) {
    if (isOsSpeechIdle()) {
      promise.resolve(false)
      return
    }
    ensureInitialized(promise) {
      synchronized(queueLock) {
        if (!isSupportedPausing || isPaused || !isSpeechLeft()) {
          promise.resolve(false)
        } else {
          isPaused = true
          pausedByApp = true
          synthesizer.stop()
          osIdleFocusRelease.arm()
          promise.resolve(true)
        }
      }
    }
  }

  override fun resume(promise: Promise) {
    if (isOsSpeechIdle()) {
      promise.resolve(false)
      return
    }
    ensureInitialized(promise) {
      synchronized(queueLock) {
        // Without pause support (before Android 8) nothing is PAUSED, but a held queue still resumes.
        if (!isPaused) {
          promise.resolve(false)
          return@ensureInitialized
        }
        if (speechQueue.none { it.status == SpeechStatus.PAUSED || it.status == SpeechStatus.PENDING }) {
          isPaused = false
          pausedByApp = false
          heldWhileIdle = false
          promise.resolve(false)
          return@ensureInitialized
        }
        if (isDucking) {
          osIdleFocusRelease.cancel()
          // Refused during a call: stay paused.
          if (!osFocusManager.requestFocus()) {
            osIdleFocusRelease.arm()
            promise.resolve(false)
            return@ensureInitialized
          }
        }
        isPaused = false
        pausedByApp = false
        heldWhileIdle = false
        speakNextItem()
        promise.resolve(true)
      }
    }
  }

  override fun speak(text: String?, promise: Promise) {
    if (text == null) {
      promise.reject("speech_error", "Text cannot be null")
      return
    }
    if (text.length > maxInputLength) {
      promise.reject(
        "speech_error",
        "Text exceeds the maximum input length of $maxInputLength characters"
      )
      return
    }
    ensureInitialized(promise, speaks = true) {
      isDucking = globalOptions["ducking"] as? Boolean ?: false
      if (isDucking) holdOsFocus()
      val utteranceId = getUniqueID()
      val queueItem = SpeechQueueItem(text = text, options = emptyMap(), utteranceId = utteranceId)
      enqueue(queueItem, promise)
    }
  }

  override fun speakWithOptions(text: String?, options: ReadableMap, promise: Promise) {
    if (text == null) {
      promise.reject("speech_error", "Text cannot be null")
      return
    }
    if (text.length > maxInputLength) {
      promise.reject(
        "speech_error",
        "Text exceeds the maximum input length of $maxInputLength characters"
      )
      return
    }
    ensureInitialized(promise, speaks = true) {
      val validatedOptions = getValidatedOptions(options)
      isDucking = validatedOptions["ducking"] as? Boolean ?: false
      if (isDucking) holdOsFocus()
      val utteranceId = getUniqueID()
      val queueItem = SpeechQueueItem(text = text, options = validatedOptions, utteranceId = utteranceId)
      enqueue(queueItem, promise)
    }
  }

  override fun getEngines(promise: Promise) {
    ensureInitialized(promise) {
      val enginesArray = Arguments.createArray()
      cachedEngines?.forEach { engine ->
        enginesArray.pushMap(
          Arguments.createMap().apply {
            putString("name", engine.name)
            putString("label", engine.label)
            putBoolean("isDefault", engine.name == synthesizer.defaultEngine)
          }
        )
      }
      promise.resolve(enginesArray)
    }
  }

  /** Null until the list is known. */
  private fun isListed(engineName: String): Boolean? = cachedEngines?.any { it.name == engineName }

  /**
   * While no engine is ready. An installed engine can still be closed to other apps (Samsung's), so
   * setEngine() looks at the list too, once one is.
   */
  private fun isEngineInstalled(name: String): Boolean {
    val service = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(name)
    return reactApplicationContext.packageManager
      .queryIntentServices(service, PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()
  }

  override fun setEngine(engineName: String, promise: Promise) {
    val refuse = { promise.reject("engine_error", "Engine '$engineName' is not available") }
    val ready = systemTts.engine
    // A list from a start that failed may be out of date.
    val available =
      if (ready != null) isListed(engineName) == true else isEngineInstalled(engineName)
    if (!available) {
      refuse()
      return
    }
    ready?.let { engine ->
      if ((selectedEngine ?: engine.defaultEngine) == engineName) {
        promise.resolve(null)
        return
      }
    }
    requestedEngines += engineName
    systemTts.restart()
    ensureInitialized(promise) {
      if (isListed(engineName) == false) refuse() else promise.resolve(null)
    }
  }

   override fun openVoiceDataInstaller(promise: Promise) {
    try {
      val activity = reactApplicationContext.currentActivity
      if (activity == null) {
        promise.reject("ACTIVITY_UNAVAILABLE", "The current activity is not available to launch the installer.")
        return
      }
      val packageManager = activity.packageManager
      val enginePackage = VoiceInstallerTarget.enginePackage(
        selected = selectedEngine,
        default = lastCreated?.defaultEngine,
        hasInstaller = { pkg ->
          Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(pkg).resolveActivity(packageManager) != null
        }
      )
      val installIntent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
        if (enginePackage != null) setPackage(enginePackage)
      }
      if (installIntent.resolveActivity(packageManager) != null) {
        activity.startActivity(installIntent)
        promise.resolve(null)
      } else {
        promise.reject("UNSUPPORTED_OPERATION", "No activity found to handle TTS voice data installation on this device.")
      }
    } catch (e: Exception) {
      promise.reject("INSTALLER_ERROR", "An unexpected error occurred while trying to open the TTS voice installer.", e)
    }
  }

  // Neural Audio Player Methods

  private fun getAudioEventData(): ReadableMap {
    return Arguments.createMap().apply {
      putInt("id", currentAudioUtteranceId)
    }
  }

  private fun cleanupAudio() {
    synchronized(audioLock) {
      audioTrack?.let { track ->
        try {
          track.stop()
          track.release()
        } catch (e: Exception) {
          // Ignore cleanup errors
        }
      }
      audioTrack = null
      isAudioPlayingState = false
      isAudioPausedState = false
      audioTrackPromise?.resolve(null)
      audioTrackPromise = null
    }
  }

  private fun stopNeuralPlayback(abandonFocus: Boolean = true) {
    cleanupAudio()
    idleFocusRelease.cancel()
    if (abandonFocus) neuralFocusManager.abandonFocus()
  }

  override fun playAudio(audioData: String?, config: ReadableMap, promise: Promise) {
    if (audioData == null) {
      promise.reject("audio_error", "Audio data cannot be null")
      return
    }

    val sampleRate = if (config.hasKey("sampleRate")) config.getInt("sampleRate") else 24000
    val channels = if (config.hasKey("channels")) config.getInt("channels") else 1
    val holdFocus = config.hasKey("holdFocus") && config.getBoolean("holdFocus")
    playPcm16({ Base64.decode(audioData, Base64.DEFAULT) }, sampleRate, channels, holdFocus, promise)
  }

  override fun playPcm16(pcm: ByteArray, sampleRate: Int, channels: Int, ducking: Boolean, promise: Promise) {
    playPcm16({ pcm }, sampleRate, channels, holdFocus = false, promise)
  }

  /**
   * [pcm] (LE Int16) is evaluated on the audio executor, off the caller's thread. With [holdFocus],
   * the chunk's natural end keeps the focus request for the utterance's next chunk; stopAudio
   * abandons it.
   */
  private fun playPcm16(
    pcm: () -> ByteArray,
    sampleRate: Int,
    channels: Int,
    holdFocus: Boolean,
    promise: Promise
  ) {
    try {
      audioExecutor.execute { playPcm16Now(pcm, sampleRate, channels, holdFocus, promise) }
    } catch (e: RejectedExecutionException) {
      // invalidate() shut the executor down.
      promise.reject("audio_error", "Audio player is shut down", e)
    }
  }

  private fun playPcm16Now(
    pcm: () -> ByteArray,
    sampleRate: Int,
    channels: Int,
    holdFocus: Boolean,
    promise: Promise
  ) {
    SpeechTrace.beginSection("TTS:playAudio")
    try {
      synchronized(audioLock) {
        if (audioInvalidated) {
          SpeechTrace.endSection()
          return
        }
        val frameBytes = pcmFrameBytes(channels)
        if (frameBytes == null) {
          SpeechTrace.endSection()
          promise.reject("audio_error", "Unsupported channel count: $channels")
          return
        }
        stopNeuralPlayback(abandonFocus = false)

        currentAudioUtteranceId++

        val decodedBytes = pcm()
        val frames = decodedBytes.size / frameBytes
        if (frames == 0) {
          // A static track's 0 marker is never reached.
          if (holdFocus) idleFocusRelease.arm() else neuralFocusManager.abandonFocus()
          SpeechTrace.endSection()
          promise.resolve(null)
          return
        }

        val channelConfig = if (frameBytes == 2) {
          AudioFormat.CHANNEL_OUT_MONO
        } else {
          AudioFormat.CHANNEL_OUT_STEREO
        }

        val bufferSize = AudioTrack.getMinBufferSize(
          sampleRate,
          channelConfig,
          AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(decodedBytes.size)

        val audioAttributes = AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build()

        val audioFormat = AudioFormat.Builder()
          .setSampleRate(sampleRate)
          .setChannelMask(channelConfig)
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .build()

        val track = AudioTrack.Builder()
          .setAudioAttributes(audioAttributes)
          .setAudioFormat(audioFormat)
          .setBufferSizeInBytes(bufferSize)
          .setTransferMode(AudioTrack.MODE_STATIC)
          .build()

        audioTrack = track

        // Acquire audio focus so we get interruption callbacks and other apps duck.
        neuralFocusManager.requestFocus()
        if (neuralFocusManager.isDucked) track.setVolume(DUCKED_VOLUME)

        track.write(decodedBytes, 0, decodedBytes.size)

        track.notificationMarkerPosition = frames

        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
          override fun onMarkerReached(track: AudioTrack?) {
            synchronized(audioLock) {
              // Late marker of a stopped or replaced track (already settled).
              if (audioTrackPromise !== promise) return
              audioTrackPromise = null
              isAudioPlayingState = false
              if (holdFocus) idleFocusRelease.arm() else neuralFocusManager.abandonFocus()
              SpeechTrace.endSection()
              emitOnFinish(getAudioEventData())
              promise.resolve(null)
            }
          }

          override fun onPeriodicNotification(track: AudioTrack?) {
            // Not used
          }
        })

        isAudioPlayingState = true
        isAudioPausedState = false

        emitOnStart(getAudioEventData())
        track.play()
        audioTrackPromise = promise
      }
    } catch (e: Exception) {
      SpeechTrace.endSection()
      stopNeuralPlayback()
      promise.reject("audio_error", "Failed to play audio: ${e.message}", e)
    }
  }

  override fun stopAudio(promise: Promise) {
    audioExecutor.execute {
      if (audioInvalidated) return@execute
      try {
        // JS also stops after a natural end; nothing was playing then, so no onStopped.
        val active = audioTrackPromise != null || isAudioPlayingState || isAudioPausedState
        stopNeuralPlayback()
        if (active) emitOnStopped(getAudioEventData())
        promise.resolve(null)
      } catch (e: Exception) {
        promise.reject("audio_error", "Failed to stop audio: ${e.message}", e)
      }
    }
  }

  override fun pauseAudio(promise: Promise) {
    audioExecutor.execute {
      if (audioInvalidated) return@execute
      try {
        synchronized(audioLock) {
          if (isAudioPlayingState && !isAudioPausedState) {
            audioTrack?.pause()
            isAudioPausedState = true
            emitOnPause(getAudioEventData())
            promise.resolve(true)
          } else {
            promise.resolve(false)
          }
        }
      } catch (e: Exception) {
        promise.reject("audio_error", "Failed to pause audio: ${e.message}", e)
      }
    }
  }

  override fun resumeAudio(promise: Promise) {
    audioExecutor.execute {
      if (audioInvalidated) return@execute
      try {
        synchronized(audioLock) {
          if (isAudioPausedState) {
            audioTrack?.play()
            isAudioPausedState = false
            emitOnResume(getAudioEventData())
            promise.resolve(true)
          } else {
            promise.resolve(false)
          }
        }
      } catch (e: Exception) {
        promise.reject("audio_error", "Failed to resume audio: ${e.message}", e)
      }
    }
  }

  override fun isAudioPlaying(promise: Promise) {
    audioExecutor.execute {
      synchronized(audioLock) {
        if (audioInvalidated) return@execute
        promise.resolve(isAudioPlayingState)
      }
    }
  }

  override fun dictOpen(path: String, promise: Promise) {
    try {
      val ok = NativeDict.open(path)
      if (!ok) {
        promise.reject("DICT_OPEN_ERROR", "Failed to open dict at $path")
        return
      }
      promise.resolve(true)
    } catch (e: UnsatisfiedLinkError) {
      promise.reject(
        "DICT_OPEN_ERROR",
        "native_dict library not available. Make sure the library is properly built.",
        e,
      )
    } catch (e: Exception) {
      promise.reject("DICT_OPEN_ERROR", "Failed to open dict: ${e.message}", e)
    }
  }

  override fun dictLookup(word: String): String? {
    return try {
      NativeDict.lookup(word)
    } catch (e: Throwable) {
      null
    }
  }

  override fun invalidate() {
    synchronized(osFocusLock) { osInvalidated = true }
    super.invalidate()
    systemTts.close {
      resetQueueState()
      // A speak() in progress may have taken it again since the release below.
      osFocusManager.abandonFocusNow()
    }

    // Drop the pending promise and queued tasks: nothing may settle into the dead JS runtime.
    synchronized(audioLock) {
      audioInvalidated = true
      audioTrackPromise = null
    }
    cleanupAudio()
    idleFocusRelease.cancel()
    // Now, not on regain: nothing may reach the dead runtime.
    neuralFocusManager.abandonFocusNow()
    osIdleFocusRelease.cancel()
    osFocusManager.abandonFocusNow()
    audioExecutor.shutdownNow()
  }
}
