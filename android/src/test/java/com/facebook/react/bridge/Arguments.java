package com.facebook.react.bridge;

/** Maps and arrays without the native library. */
public class Arguments {
  public static WritableMap createMap() {
    return new JavaOnlyMap();
  }

  public static WritableArray createArray() {
    return new JavaOnlyArray();
  }
}
