package com.pocketpalai.speech

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.concurrent.thread

/** The test thread is the main thread: when it waits for the engine, [timeout] fails the test. */
class SystemTtsTest {
  @get:Rule
  val timeout: Timeout = Timeout.seconds(10)

  /** Like the framework, holds its own lock while it connects and reports, and in every call. */
  private inner class Engine(val number: Int, private val onInit: (Boolean) -> Unit) {
    private val frameworkLock = Any()
    @Volatile var reported = false

    fun report(ok: Boolean) = synchronized(frameworkLock) {
      reported = true
      onInit(ok)
    }

    /** Connects until the returned function is called, then reports success. */
    fun connectSlowly(): () -> Unit {
      val holding = CountDownLatch(1)
      val answer = CountDownLatch(1)
      val setup = thread(isDaemon = true) {
        synchronized(frameworkLock) {
          holding.countDown()
          answer.await()
          report(true)
        }
      }
      holding.await()
      return {
        answer.countDown()
        setup.join()
        settle()
      }
    }

    fun call(name: String) = synchronized(frameworkLock) {
      assertTrue("$name before the init callback", reported)
      record("$name $number")
    }
  }

  private class Hang(val call: String) {
    val end = CountDownLatch(1)
  }

  private val tasks = LinkedBlockingQueue<Runnable>()
  private val worker = ThreadPoolExecutor(1, 1, 0, MILLISECONDS, tasks) { task ->
    Thread(task, "worker").apply { isDaemon = true }
  }
  private val engines = CopyOnWriteArrayList<Engine>()
  private val log = CopyOnWriteArrayList<String>()
  private val scheduled = mutableListOf<Pair<Long, Runnable>>()
  private var now = 0L
  @Volatile private var hang: Hang? = null
  @Volatile private var hanging = false
  @Volatile private var failInCreate = false
  @Volatile private var refusesStop = false

  private var tts = tts(frameworkReconnects = true)

  private fun tts(frameworkReconnects: Boolean) = SystemTts<Engine>(
    worker = worker,
    schedule = { delayMs, task -> synchronized(scheduled) { scheduled += now + delayMs to task } },
    create = { onInit ->
      record("create ${engines.size + 1}")
      Engine(engines.size + 1, onInit).also {
        engines += it
        if (failInCreate) throw SecurityException("Not allowed to bind to service")
      }
    },
    configure = { it.call("configure") },
    stopSpeech = { record("stopSpeech") },
    onTimeout = { log += "timeout" },
    stop = {
      if (refusesStop) it.call("refused stop")
      !refusesStop
    },
    shutdown = { it.call("shutdown") },
    frameworkReconnects = frameworkReconnects,
  )

  @After
  fun tearDown() {
    worker.shutdownNow()
  }

  private fun record(entry: String) {
    log += if (Thread.currentThread().name == "worker") entry else "$entry off the worker"
    hang?.takeIf { it.call == entry }?.let {
      hanging = true
      it.end.await()
      hanging = false
    }
  }

  private fun hangIn(call: String) = Hang(call).also { hang = it }

  /** Waits until the worker has nothing left to do, or hangs. */
  private fun settle() {
    var idle = false
    while (!idle) {
      val done = CountDownLatch(1)
      worker.execute {
        idle = tasks.isEmpty()
        done.countDown()
      }
      while (!done.await(1, MILLISECONDS)) if (hanging) return
    }
  }

  private fun end(hang: Hang) {
    this.hang = null
    hanging = false
    hang.end.countDown()
    settle()
  }

  private fun advance(ms: Long) {
    val end = now + ms
    settle()
    while (true) {
      val next = synchronized(scheduled) {
        scheduled.filter { it.first <= end }.minByOrNull { it.first }?.also { scheduled -= it }
      } ?: break
      now = next.first
      next.second.run()
      settle()
    }
    now = end
  }

  private fun submit(name: String, speaks: Boolean = false, run: () -> Unit = {}) {
    tts.submit(SystemTts.Call(speaks, { record(name); run() }) { log += "$name failed: $it" })
    settle()
  }

  private fun ready() {
    submit("first")
    engines.last().report(true)
    settle()
    log.clear()
  }

  private fun failed(name: String) = "$name failed: Failed to initialize TTS engine"

  @Test
  fun theFirstCallStartsTheEngineAndNothingElseDoes() {
    tts.post { record("task") }
    settle()
    assertEquals(listOf("task"), log)

    submit("a")
    submit("b")
    assertEquals(listOf("task", "create 1"), log)
    engines[0].report(true)
    submit("c")
    assertEquals(listOf("task", "create 1", "configure 1", "a", "b", "c"), log)
  }

  @Test
  fun anEngineThatNeverAnswersFailsTheCallsAndTheNextCallTriesANewOne() {
    submit("a")
    engines[0].connectSlowly()
    advance(20_000)
    submit("b")
    advance(6_999)
    assertEquals(listOf("create 1"), log)
    advance(1)
    assertEquals(listOf("create 1", "timeout", failed("a"), failed("b")), log)

    log.clear()
    submit("c")
    engines[1].connectSlowly()
    advance(26_999)
    assertEquals(listOf("create 2"), log)
    advance(1)
    assertEquals(listOf("create 2", "timeout", failed("c")), log)
  }

  @Test
  fun anEngineThatHangsWhileItIsConfiguredFailsTheCall() {
    val hang = hangIn("configure 1")
    submit("a")
    engines[0].report(true)
    advance(27_000)
    assertEquals(listOf("create 1", "configure 1", "timeout", failed("a")), log)
    end(hang)
    assertEquals("shutdown 1", log.last())
  }

  @Test
  fun aSlowEngineKeepsItsFirstInstance() {
    submit("a")
    val answer = engines[0].connectSlowly()
    advance(12_000)
    answer()
    advance(60_000)
    assertEquals(listOf("create 1", "configure 1", "a"), log)
  }

  @Test
  fun anErrorIsRetriedThreeTimesWithANewInstance() {
    submit("a")
    for ((attempt, delayMs) in listOf(1_000L, 2_000L, 4_000L).withIndex()) {
      engines.last().report(false)
      advance(delayMs - 1)
      assertEquals(attempt + 1, engines.size)
      advance(1)
      assertEquals(attempt + 2, engines.size)
    }
    assertFalse(failed("a") in log)
    engines.last().report(false)
    advance(60_000)
    assertEquals(4, engines.size)
    assertEquals(1, log.count { it == failed("a") })
    assertEquals(4, log.count { it.startsWith("shutdown") })
  }

  @Test
  fun aCallAfterAFailedStartGetsAllItsRetries() {
    for (name in listOf("a", "b")) {
      submit(name)
      repeat(4) {
        engines.last().report(false)
        advance(4_000)
      }
      assertEquals(failed(name), log.last { it.startsWith(name) })
    }
    assertEquals(8, engines.size)
  }

  @Test
  fun anErrorWithNoCallWaitingIsNotRetried() {
    tts.restart()
    settle()
    engines[0].report(false)
    advance(60_000)
    assertEquals(1, engines.size)
  }

  @Test
  fun anEngineThatCannotBeCreatedIsAnError() {
    failInCreate = true
    submit("a")
    advance(60_000)
    assertEquals(4, engines.size)
    assertEquals(failed("a"), log.last())
    assertEquals(1, log.count { it == failed("a") })
  }

  @Test
  fun lateAnswersFromDroppedInstancesOnlyShutThemDown() {
    submit("a")
    advance(27_000)
    submit("b")
    advance(27_000)
    submit("c")
    log.clear()

    val threads = listOf(engines[0] to true, engines[1] to false).map { (engine, ok) ->
      thread { engine.report(ok) }
    }
    threads.forEach { it.join() }
    advance(10_000)
    assertEquals(listOf("shutdown 1", "shutdown 2"), log.sorted())

    engines[2].report(true)
    settle()
    assertEquals(listOf("configure 3", "c"), log.drop(2))
  }

  @Test
  fun closeBeforeARetryCreatesAndSettlesNothing() {
    submit("a")
    engines[0].report(false)
    settle()
    log.clear()
    tts.close { record("last") }
    submit("b")
    tts.post { record("task") }
    advance(60_000)
    assertEquals(listOf("last"), log)
  }

  @Test
  fun closeDuringAHungCallReturnsAndCleansUpAfterIt() {
    ready()
    val hang = hangIn("a")
    submit("a")
    submit("b")
    tts.close { record("last") }
    advance(60_000)
    assertEquals(listOf("a"), log)
    end(hang)
    assertEquals(listOf("a", "last", "shutdown 1"), log)
  }

  @Test
  fun restartWhileStartingMovesTheCallsToTheNewEngineWithTheFullTime() {
    submit("a")
    val answer = engines[0].connectSlowly()
    advance(20_000)
    tts.restart()
    submit("b")
    advance(26_999)
    assertEquals(listOf("create 1", "create 2"), log)

    engines[1].report(true)
    settle()
    assertEquals(listOf("configure 2", "a", "b"), log.drop(2))
    answer()
    advance(60_000)
    assertEquals(listOf("shutdown 1"), log.drop(5))
  }

  @Test
  fun restartWhenReadyRunsTheQueuedCallsOnTheOldEngineFirst() {
    ready()
    val hang = hangIn("a")
    submit("a")
    submit("b")
    tts.restart()
    submit("c")
    end(hang)
    engines[1].report(true)
    settle()
    assertEquals(
      listOf("a", "b", "stopSpeech", "shutdown 1", "create 2", "configure 2", "c"),
      log
    )
  }

  @Test
  fun aCallThatHangsFailsWithTheOnesBehindItAndTheNextCallGetsANewEngine() {
    ready()
    val hang = hangIn("a")
    submit("a", speaks = true)
    submit("b")
    assertTrue(tts.hasUnfinishedSpeech)
    advance(27_000)
    assertEquals(listOf("a", "timeout", failed("a"), failed("b")), log)
    assertFalse(tts.hasUnfinishedSpeech)
    assertEquals(null, tts.engine)

    log.clear()
    end(hang)
    submit("c")
    engines[1].report(true)
    settle()
    assertEquals(listOf("stopSpeech", "shutdown 1", "create 2", "configure 2", "c"), log)
  }

  @Test
  fun aShutdownThatHangsOnlyDelaysTheNextEngine() {
    submit("a")
    advance(27_000)
    val hang = hangIn("shutdown 1")
    engines[0].report(true)
    settle()
    assertTrue(hanging)
    log.clear()
    submit("b")
    advance(27_000)
    assertEquals(listOf("timeout", failed("b")), log)
    submit("c")
    end(hang)
    assertEquals("create 2", log.last())
  }

  @Test
  fun aCallThatThrowsFailsAlone() {
    ready()
    submit("a") { throw IllegalStateException("no voice") }
    submit("b")
    advance(60_000)
    assertEquals(listOf("a", "a failed: no voice", "b"), log)
  }

  @Test
  fun anEngineThatRefusesStopIsNotShutDownUntilItAccepts() {
    ready()
    refusesStop = true
    tts.close {}
    advance(2_999)
    assertEquals(listOf("refused stop 1", "refused stop 1"), log)
    refusesStop = false
    advance(1)
    assertEquals(listOf("refused stop 1", "refused stop 1", "shutdown 1"), log)
  }

  @Test
  fun anEngineThatKeepsRefusingStopIsLeftAfterFiveRetries() {
    ready()
    refusesStop = true
    tts.close {}
    settle()
    for ((retry, delayMs) in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L).withIndex()) {
      advance(delayMs - 1)
      assertEquals(retry + 1, log.size)
      advance(1)
      assertEquals(retry + 2, log.size)
    }
    advance(120_000)
    assertEquals(List(6) { "refused stop 1" }, log)
  }

  /** Android 12 and later: stop() would start a dying engine again, and nothing else does. */
  @Test
  fun anEngineThatFailedToStartIsOnlyShutDownWhenTheFrameworkLeavesItDead() {
    tts = tts(frameworkReconnects = false)
    refusesStop = true
    submit("a")
    for (delayMs in listOf(1_000L, 2_000L, 4_000L, 60_000L)) {
      engines.last().report(false)
      advance(delayMs)
    }
    assertEquals(4, engines.size)
    assertEquals((1..4).map { "shutdown $it" }, log.filter { "stop" in it || "shutdown" in it })
  }

  /** A late answer means the engine lives: it may be reconnecting, so stop() decides. */
  @Test
  fun aLateSuccessIsStillStoppedFirst() {
    tts = tts(frameworkReconnects = false)
    submit("a")
    advance(27_000)
    refusesStop = true
    engines.last().report(true)
    settle()
    assertEquals(listOf("refused stop 1"), log.filter { "stop" in it || "shutdown" in it })
  }

  /** Before Android 12 the framework reconnects it, and only stop() tells when shutdown() is safe. */
  @Test
  fun anEngineThatFailedToStartIsStoppedFirstWhenTheFrameworkReconnectsIt() {
    refusesStop = true
    submit("a")
    engines.last().report(false)
    settle()
    assertEquals(listOf("refused stop 1"), log.filter { "stop" in it || "shutdown" in it })
  }
}
