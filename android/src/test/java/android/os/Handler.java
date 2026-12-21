package android.os;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** A main thread with a virtual clock: delayed tasks run in {@link #advance}, on its caller. */
public class Handler {
  private static final class Task {
    final long at;
    final Runnable run;

    Task(long at, Runnable run) {
      this.at = at;
      this.run = run;
    }
  }

  private static final List<Task> tasks = new ArrayList<>();
  private static long now;

  public Handler(Looper looper) {}

  public static synchronized void reset() {
    tasks.clear();
    now = 0;
  }

  public final boolean postDelayed(Runnable run, long delayMs) {
    synchronized (Handler.class) {
      return tasks.add(new Task(now + delayMs, run));
    }
  }

  public static void advance(long ms) {
    long end = now + ms;
    for (Task task = next(end); task != null; task = next(end)) task.run.run();
    now = end;
  }

  private static synchronized Task next(long end) {
    Task next = tasks.stream()
        .filter(task -> task.at <= end)
        .min(Comparator.comparingLong(task -> task.at))
        .orElse(null);
    if (next != null) {
      tasks.remove(next);
      now = next.at;
    }
    return next;
  }
}
