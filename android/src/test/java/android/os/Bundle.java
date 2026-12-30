package android.os;

import java.util.HashMap;
import java.util.Map;

/** Keeps what the module puts in. */
public class Bundle {
  private final Map<String, Float> floats = new HashMap<>();

  public void putFloat(String key, float value) {
    floats.put(key, value);
  }

  public float getFloat(String key) {
    return floats.get(key);
  }
}
