package android.media;

/** Grants every focus request unless {@link #refuses}; a test drives the listener of the one that holds it. */
public class AudioManager {
  public static final int AUDIOFOCUS_GAIN = 1;
  public static final int AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK = 3;
  public static final int AUDIOFOCUS_LOSS = -1;
  public static final int AUDIOFOCUS_LOSS_TRANSIENT = -2;
  public static final int AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3;
  public static final int AUDIOFOCUS_REQUEST_FAILED = 0;
  public static final int AUDIOFOCUS_REQUEST_GRANTED = 1;

  public interface OnAudioFocusChangeListener {
    void onAudioFocusChange(int focusChange);
  }

  public static volatile OnAudioFocusChangeListener holder;
  /** As during a call. */
  public static volatile boolean refuses;

  public static void reset() {
    holder = null;
    refuses = false;
  }

  public int requestAudioFocus(OnAudioFocusChangeListener listener, int stream, int duration) {
    if (refuses) return AUDIOFOCUS_REQUEST_FAILED;
    holder = listener;
    return AUDIOFOCUS_REQUEST_GRANTED;
  }

  public int abandonAudioFocus(OnAudioFocusChangeListener listener) {
    if (holder == listener) holder = null;
    return AUDIOFOCUS_REQUEST_GRANTED;
  }
}
