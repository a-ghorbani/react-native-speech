package android.content.pm;

import android.content.Intent;
import java.util.Collections;
import java.util.List;

/** One package has a speech service: {@link #ENGINE}. */
public class PackageManager {
  public static final int MATCH_DEFAULT_ONLY = 0x10000;
  public static final String ENGINE = "other";

  public List<ResolveInfo> queryIntentServices(Intent intent, int flags) {
    return "android.intent.action.TTS_SERVICE".equals(intent.getAction())
            && ENGINE.equals(intent.getPackage())
        ? Collections.singletonList(new ResolveInfo())
        : Collections.emptyList();
  }
}
