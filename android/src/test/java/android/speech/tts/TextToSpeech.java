package android.speech.tts;

import android.content.Context;
import android.os.Bundle;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

/**
 * Like the framework, holds {@link #startLock} while it calls onInit and in every engine call.
 *
 * <p>The engine synthesizes its queue in order and plays the results in order, on two threads, and
 * sends callbacks one way. Here each of the three moves only when a test calls {@link #synthesize},
 * {@link #play} or {@link #deliver}, so a test chooses the interleaving.
 */
public class TextToSpeech {
  public static final int SUCCESS = 0;
  public static final int ERROR = -1;
  public static final int QUEUE_FLUSH = 0;

  public interface OnInitListener {
    void onInit(int status);
  }

  public static class Engine {
    public static final String KEY_PARAM_VOLUME = "volume";
  }

  public static class EngineInfo {
    public String name;
    public String label;

    EngineInfo(String name) {
      this.name = name;
      this.label = name;
    }
  }

  /** What becomes of an utterance: an error or an empty one is reported without waiting its turn. */
  public enum Outcome {
    PLAYS,
    REFUSED,
    FAILS_BEFORE_PLAYBACK,
    FAILS_IN_PLAYBACK,
    IS_EMPTY
  }

  private static final class Item {
    final String text;
    final String id;
    final Outcome outcome;
    boolean synthesized;
    boolean stopped;

    /** Without an id: the engine loading a voice. */
    Item(String text, String id) {
      this.text = text;
      this.id = id;
      this.outcome = outcomes.getOrDefault(text, Outcome.PLAYS);
    }

    boolean isPlayed() {
      return id != null
          && (outcome == Outcome.PLAYS || outcome == Outcome.FAILS_IN_PLAYBACK);
    }
  }

  public static final List<TextToSpeech> instances = new CopyOnWriteArrayList<>();
  /** Every engine call, as "instance number, name". */
  public static final List<String> calls = new CopyOnWriteArrayList<>();
  /** Engine calls that block until their latch opens, by name. */
  public static final Map<String, CountDownLatch> hangs = new ConcurrentHashMap<>();
  /** By text. */
  public static final Map<String, Outcome> outcomes = new ConcurrentHashMap<>();
  /** The speech rate each text was given with. */
  public static final Map<String, Float> rates = new ConcurrentHashMap<>();
  /** The volume of each speak(), in order, as "text volume". */
  public static final List<String> volumes = new CopyOnWriteArrayList<>();
  /** What was played, in order: the text, or "text (cut)". */
  public static final List<String> heard = new CopyOnWriteArrayList<>();
  public static volatile boolean loadsVoices;
  /** The names getEngines() lists; null: it throws. */
  public static volatile List<String> listed;

  public static void reset() {
    instances.clear();
    calls.clear();
    hangs.clear();
    outcomes.clear();
    rates.clear();
    volumes.clear();
    heard.clear();
    loadsVoices = false;
    listed = Arrays.asList("default", "other");
  }

  public static int getMaxSpeechInputLength() {
    return 4000;
  }

  public final Object startLock = new Object();
  public final String engine;
  public volatile UtteranceProgressListener listener;
  public volatile String lastUtteranceId;
  private final int number = instances.size() + 1;
  private final OnInitListener onInit;
  private volatile boolean connected;
  private volatile float rate;
  private final Object queueLock = new Object();
  private final Deque<Item> accepted = new ArrayDeque<>();
  private final Deque<Item> audio = new ArrayDeque<>();
  private final Deque<Runnable> callbacks = new ArrayDeque<>();
  private Item synthesizing;
  private Item playing;
  /** What isSpeaking() sees: a stop() clears it although the synthesis thread is still busy. */
  private Item current;

  public TextToSpeech(Context context, OnInitListener onInit, String engine) {
    this.onInit = onInit;
    this.engine = engine;
    instances.add(this);
  }

  public void report(int status) {
    synchronized (startLock) {
      connected = status == SUCCESS;
      onInit.onInit(status);
    }
  }

  private int call(String name) {
    synchronized (startLock) {
      if (!connected) return ERROR;
      calls.add(number + " " + name);
      CountDownLatch hang = hangs.get(name);
      if (hang != null) {
        try {
          hang.await();
        } catch (InterruptedException e) {
          throw new AssertionError(e);
        }
      }
      return SUCCESS;
    }
  }

  public int speak(CharSequence text, int queueMode, Bundle params, String utteranceId) {
    lastUtteranceId = utteranceId;
    if (call("speak " + text) == ERROR) return ERROR;
    Item item = new Item(text.toString(), utteranceId);
    rates.put(item.text, rate);
    volumes.add(text + " " + params.getFloat(Engine.KEY_PARAM_VOLUME));
    synchronized (queueLock) {
      if (queueMode == QUEUE_FLUSH) stopOurs();
      if (item.outcome == Outcome.REFUSED) {
        callbacks.add(() -> listener.onError(item.id));
        return ERROR;
      }
      accepted.add(item);
    }
    return SUCCESS;
  }

  public int stop() {
    if (call("stop") == ERROR) return ERROR;
    synchronized (queueLock) {
      stopOurs();
    }
    return SUCCESS;
  }

  private void stopOurs() {
    stopCurrent();
    audio.forEach(item -> callbacks.add(() -> listener.onStop(item.id, false)));
    audio.clear();
  }

  /** Another app cleared the engine's queue: what waits for playback is dropped without a report. */
  public void flushByAnotherApp() {
    synchronized (queueLock) {
      stopCurrent();
      audio.clear();
    }
  }

  private void stopCurrent() {
    accepted.forEach(item -> item.stopped = true);
    if (current != null && current.id != null) {
      Item item = current;
      item.stopped = true;
      if (item != playing) {
        audio.remove(item);
        callbacks.add(() -> listener.onStop(item.id, false));
      }
    }
    current = null;
    if (playing != null) playing.stopped = true;
  }

  /** Every later call fails, and nothing is reported. */
  public void disconnect() {
    connected = false;
  }

  /** The engine's process died and was started again: what it had is gone, without a report. */
  public void crash() {
    synchronized (queueLock) {
      accepted.clear();
      audio.clear();
      callbacks.clear();
      synthesizing = playing = current = null;
    }
  }

  /** Begins or ends the synthesis of one item; false when there is nothing to do. */
  public boolean synthesize() {
    synchronized (queueLock) {
      if (synthesizing == null) {
        Item item = accepted.poll();
        if (item == null) return false;
        if (!item.stopped) {
          synthesizing = current = item;
          if (item.isPlayed()) audio.add(item);
        } else if (item.id != null) {
          callbacks.add(() -> listener.onStop(item.id, false));
        }
        return true;
      }
      Item item = synthesizing;
      synthesizing = null;
      if (current == item) current = null;
      item.synthesized = true;
      if (item.id == null || item.stopped) return true;
      if (item.outcome == Outcome.IS_EMPTY) {
        callbacks.add(() -> listener.onDone(item.id));
      } else if (item.outcome == Outcome.FAILS_BEFORE_PLAYBACK || audio.contains(item)
          && item.outcome == Outcome.FAILS_IN_PLAYBACK) {
        audio.remove(item);
        callbacks.add(() -> listener.onError(item.id));
      }
      return true;
    }
  }

  /** Begins or ends the playback of one item; false when there is nothing to do. */
  public boolean play() {
    synchronized (queueLock) {
      if (playing == null) {
        Item item = audio.poll();
        if (item == null) return false;
        playing = item;
        callbacks.add(() -> listener.onStart(item.id));
        return true;
      }
      Item item = playing;
      if (!item.stopped && !item.synthesized) return false;
      playing = null;
      if (item.stopped) {
        heard.add(item.text + " (cut)");
        callbacks.add(() -> listener.onStop(item.id, true));
      } else if (item.outcome == Outcome.FAILS_IN_PLAYBACK) {
        heard.add(item.text + " (cut)");
        callbacks.add(() -> listener.onError(item.id));
      } else {
        heard.add(item.text);
        callbacks.add(() -> listener.onDone(item.id));
      }
      return true;
    }
  }

  /** Delivers one callback; false when there is none. */
  public boolean deliver() {
    Runnable callback;
    synchronized (queueLock) {
      callback = callbacks.poll();
    }
    if (callback == null) return false;
    callback.run();
    return true;
  }

  public void shutdown() {
    call("shutdown");
  }

  public Set<Voice> getVoices() {
    call("getVoices");
    return null;
  }

  public int setLanguage(Locale locale) {
    if (loadsVoices) {
      synchronized (queueLock) {
        accepted.add(new Item("", null));
      }
    }
    return SUCCESS;
  }

  public int setPitch(float pitch) {
    return SUCCESS;
  }

  public int setSpeechRate(float rate) {
    this.rate = rate;
    return SUCCESS;
  }

  /** Also true while a voice loads; still false for an utterance the engine has only accepted. */
  public boolean isSpeaking() {
    synchronized (queueLock) {
      return current != null || playing != null || !audio.isEmpty();
    }
  }

  public int setOnUtteranceProgressListener(UtteranceProgressListener listener) {
    this.listener = listener;
    return SUCCESS;
  }

  public List<EngineInfo> getEngines() {
    if (listed == null) throw new IllegalStateException("The system server died");
    return listed.stream().map(EngineInfo::new).collect(Collectors.toList());
  }

  public String getDefaultEngine() {
    return "default";
  }
}
