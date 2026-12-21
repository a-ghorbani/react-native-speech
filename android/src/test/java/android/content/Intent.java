package android.content;

/** Keeps what the module sets. */
public class Intent {
  private final String action;
  private String packageName;

  public Intent(String action) {
    this.action = action;
  }

  public Intent setPackage(String packageName) {
    this.packageName = packageName;
    return this;
  }

  public String getAction() {
    return action;
  }

  public String getPackage() {
    return packageName;
  }
}
