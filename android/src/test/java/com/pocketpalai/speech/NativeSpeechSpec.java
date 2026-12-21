package com.pocketpalai.speech;

import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReadableMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stands in for the generated spec: records the events instead of sending them to native code. */
public abstract class NativeSpeechSpec extends ReactContextBaseJavaModule {
  public static final List<String> events = new CopyOnWriteArrayList<>();
  /** The events of utterances, as "name id". */
  public static final List<String> utteranceEvents = new CopyOnWriteArrayList<>();
  /** From the last interruption that ended. */
  public static volatile boolean shouldResume;

  public static void reset() {
    events.clear();
    utteranceEvents.clear();
  }

  public NativeSpeechSpec(ReactApplicationContext reactContext) {
    super(reactContext);
  }

  private static void record(String name, ReadableMap value) {
    events.add(name);
    utteranceEvents.add(name + " " + value.getInt("id"));
  }

  protected final void emitOnStart(ReadableMap value) {
    record("onStart", value);
  }

  protected final void emitOnFinish(ReadableMap value) {
    record("onFinish", value);
  }

  protected final void emitOnError(ReadableMap value) {
    record("onError", value);
  }

  protected final void emitOnPause(ReadableMap value) {
    record("onPause", value);
  }

  protected final void emitOnResume(ReadableMap value) {
    record("onResume", value);
  }

  protected final void emitOnStopped(ReadableMap value) {
    record("onStopped", value);
  }

  protected final void emitOnProgress(ReadableMap value) {
    record("onProgress", value);
  }

  protected final void emitOnAudioInterruption(ReadableMap value) {
    if (value.hasKey("shouldResume")) shouldResume = value.getBoolean("shouldResume");
    events.add("onAudioInterruption " + value.getString("type"));
  }
}
