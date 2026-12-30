package android.content.pm;

import android.content.Intent;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Two packages have a speech service; TextToSpeech does not list {@link #CLOSED_ENGINE}. */
public class PackageManager {
  public static final int MATCH_DEFAULT_ONLY = 0x10000;
  public static final String ENGINE = "other";
  public static final String CLOSED_ENGINE = "closed";

  public List<ResolveInfo> queryIntentServices(Intent intent, int flags) {
    return "android.intent.action.TTS_SERVICE".equals(intent.getAction())
            && Arrays.asList(ENGINE, CLOSED_ENGINE).contains(intent.getPackage())
        ? Collections.singletonList(new ResolveInfo())
        : Collections.emptyList();
  }
}
