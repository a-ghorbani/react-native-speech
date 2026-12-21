package android.speech.tts;

import android.content.Context;
import android.os.Bundle;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/** Like the framework, holds {@link #startLock} while it calls onInit and in every engine call. */
public class TextToSpeech {
  public static final int SUCCESS = 0;
  public static final int ERROR = -1;

  public interface OnInitListener {
    void onInit(int status);
  }

  public static class EngineInfo {
    public String name;
    public String label;

    EngineInfo(String name) {
      this.name = name;
      this.label = name;
    }
  }

  public static final List<TextToSpeech> instances = new CopyOnWriteArrayList<>();
  /** Every engine call, as "instance number, name". */
  public static final List<String> calls = new CopyOnWriteArrayList<>();
  /** Engine calls that block until their latch opens, by name. */
  public static final Map<String, CountDownLatch> hangs = new ConcurrentHashMap<>();

  public static void reset() {
    instances.clear();
    calls.clear();
    hangs.clear();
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
    return call("speak " + text);
  }

  public int stop() {
    return call("stop");
  }

  public void shutdown() {
    call("shutdown");
  }

  public Set<Voice> getVoices() {
    call("getVoices");
    return null;
  }

  public int setLanguage(Locale locale) {
    return SUCCESS;
  }

  public int setPitch(float pitch) {
    return SUCCESS;
  }

  public int setSpeechRate(float rate) {
    return SUCCESS;
  }

  public boolean isSpeaking() {
    return false;
  }

  public int setOnUtteranceProgressListener(UtteranceProgressListener listener) {
    this.listener = listener;
    return SUCCESS;
  }

  public List<EngineInfo> getEngines() {
    return Arrays.asList(new EngineInfo("default"), new EngineInfo("other"));
  }

  public String getDefaultEngine() {
    return "default";
  }
}
