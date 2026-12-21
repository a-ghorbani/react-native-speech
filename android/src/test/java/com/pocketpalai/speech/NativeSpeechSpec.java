package com.pocketpalai.speech;

import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReadableMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stands in for the generated spec: records the events instead of sending them to native code. */
public abstract class NativeSpeechSpec extends ReactContextBaseJavaModule {
  public static final List<String> events = new CopyOnWriteArrayList<>();

  public NativeSpeechSpec(ReactApplicationContext reactContext) {
    super(reactContext);
  }

  protected final void emitOnStart(ReadableMap value) {
    events.add("onStart");
  }

  protected final void emitOnFinish(ReadableMap value) {
    events.add("onFinish");
  }

  protected final void emitOnError(ReadableMap value) {
    events.add("onError");
  }

  protected final void emitOnPause(ReadableMap value) {
    events.add("onPause");
  }

  protected final void emitOnResume(ReadableMap value) {
    events.add("onResume");
  }

  protected final void emitOnStopped(ReadableMap value) {
    events.add("onStopped");
  }

  protected final void emitOnProgress(ReadableMap value) {
    events.add("onProgress");
  }

  protected final void emitOnAudioInterruption(ReadableMap value) {
    events.add("onAudioInterruption " + value.getString("type"));
  }
}
