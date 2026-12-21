package com.pocketpalai.speech

import java.util.concurrent.Executor

/**
 * Starts the system speech engine on the first call that needs it. Everything that touches an engine
 * runs on [worker], one task at a time: any call into it blocks for as long as the engine hangs.
 *
 * [lock] is never held across a call into an engine. An engine is left alone until its init callback:
 * the framework holds the engine's own lock while it connects, and the main thread needs that lock too.
 */
internal class SystemTts<T : Any>(
  private val worker: Executor,
  private val schedule: (Long, Runnable) -> Unit,
  private val create: (onInit: (Boolean) -> Unit) -> T,
  private val configure: (T) -> Unit,
  private val stopSpeech: () -> Unit,
  private val onTimeout: () -> Unit,
  /** Returns false when the engine refuses the call. */
  private val stop: (T) -> Boolean,
  private val shutdown: (T) -> Unit,
  /** Whether the framework reconnects an engine that died (before Android 12). */
  private val frameworkReconnects: Boolean,
) {
  class Call(val speaks: Boolean, val run: () -> Unit, val fail: (String) -> Unit)

  private enum class State { STOPPED, STARTING, READY, CLOSED }

  private val lock = Any()
  private var state = State.STOPPED
  private var attempt = 0
  private var retries = 0
  private var clock = 0
  private val unfinished = mutableListOf<Call>()

  /** The engine in use, once it is ready. */
  var engine: T? = null
    get() = synchronized(lock) { field }
    private set

  val hasUnfinishedSpeech: Boolean
    get() = synchronized(lock) { unfinished.any { it.speaks } }

  /**
   * Runs [call] when the engine is ready. Once a call has waited [TIMEOUT_MS] the engine hangs: every
   * unfinished call fails, newer ones too, and the next call starts a new engine.
   */
  fun submit(call: Call) {
    synchronized(lock) {
      if (state == State.CLOSED) return
      unfinished += call
      if (state == State.READY) execute(call)
      if (state == State.STOPPED) start()
      startClock(call)
    }
  }

  /** Runs [task] in order with the calls, without starting the engine. */
  fun post(task: () -> Unit) {
    worker.execute {
      if (synchronized(lock) { state != State.CLOSED }) runCatching(task)
    }
  }

  /** Replaces the engine; calls still waiting go to the new one, with the full [TIMEOUT_MS]. */
  fun restart() {
    synchronized(lock) {
      if (state == State.CLOSED) return
      retire(stopSpeech)
      retries = 0
      clock++
      unfinished.forEach(::startClock)
      start()
    }
  }

  /** No call starts and no engine is created after this; [last] runs behind the call in progress. */
  fun close(last: () -> Unit) {
    synchronized(lock) {
      state = State.CLOSED
      unfinished.clear()
      worker.execute { runCatching(last) }
      retire {}
    }
  }

  private fun startClock(call: Call) {
    val id = clock
    schedule(TIMEOUT_MS, Runnable { expire(call, id) })
  }

  private fun expire(call: Call, id: Int) {
    val failed = synchronized(lock) {
      if (id != clock || call !in unfinished) return
      giveUp()
    }
    onTimeout()
    failed.forEach { it.fail(START_FAILED) }
  }

  private fun execute(call: Call) {
    worker.execute {
      if (synchronized(lock) { call in unfinished }) {
        try {
          call.run()
        } catch (e: Exception) {
          call.fail(e.message ?: "Unknown error")
        }
      }
      synchronized(lock) { unfinished -= call }
    }
  }

  private fun start(delayMs: Long = 0) {
    state = State.STARTING
    val id = ++attempt
    val open = Runnable { worker.execute { open(id) } }
    if (delayMs == 0L) open.run() else schedule(delayMs, open)
  }

  private fun isCurrent(id: Int) = synchronized(lock) { state == State.STARTING && id == attempt }

  private fun open(id: Int) {
    if (!isCurrent(id)) return
    var created: T? = null
    try {
      // The callback can come inside the constructor, on any thread, and long after we gave up.
      created = create { ok -> worker.execute { onInit(id, created, ok) } }
    } catch (_: Exception) {
      onInit(id, null, false)
    }
  }

  private fun onInit(id: Int, created: T?, ok: Boolean) {
    val configured = ok && created != null && isCurrent(id) &&
      runCatching { configure(created) }.isSuccess
    val failed = synchronized(lock) {
      when {
        !isCurrent(id) -> emptyList()
        configured -> {
          state = State.READY
          engine = created
          unfinished.forEach(::execute)
          return
        }
        retries < MAX_RETRIES && unfinished.isNotEmpty() -> {
          start(1000L shl retries++)
          emptyList()
        }
        else -> giveUp()
      }
    }
    failed.forEach { it.fail(START_FAILED) }
    when {
      created == null -> Unit
      ok || frameworkReconnects -> dispose(created)
      // Nothing reconnects it, unless stop() does: that would start a dying engine again.
      else -> runCatching { shutdown(created) }
    }
  }

  private fun giveUp(): List<Call> {
    state = State.STOPPED
    retries = 0
    retire(stopSpeech)
    return unfinished.toList().also { unfinished.clear() }
  }

  private fun retire(before: () -> Unit) {
    val old = engine ?: return
    engine = null
    worker.execute {
      runCatching(before)
      dispose(old)
    }
  }

  /**
   * On [worker]. After an engine crash the framework reconnects the same instance, and main then needs
   * the lock [shutdown] holds across its engine calls. Until that is over [stop] fails without an
   * engine call. An engine that keeps refusing is left to the framework.
   */
  private fun dispose(old: T, tries: Int = 0) {
    val done = runCatching { stop(old).also { if (it) shutdown(old) } }.getOrDefault(true)
    if (done || tries == MAX_SHUTDOWN_RETRIES) return
    schedule(1000L shl tries, Runnable { worker.execute { dispose(old, tries + 1) } })
  }

  companion object {
    const val TIMEOUT_MS = 27_000L
    private const val MAX_RETRIES = 3
    private const val MAX_SHUTDOWN_RETRIES = 5
    private const val START_FAILED = "Failed to initialize TTS engine"
  }
}
