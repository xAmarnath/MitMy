package dev.iqoo.capture;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;

/** Read-only public status for the optional, scoped Vector hook. No secrets or traffic. */
public final class CtPolicyProvider extends ContentProvider {
  /** A read grant makes this public provider visible to scoped apps on Android 11+.
   * No private files, certificate key, or captured traffic are exposed here. */
  static void publishVisibility(Context context) {
    Context app = context.getApplicationContext();
    new Thread(() -> {
      try {
        for (android.content.pm.ApplicationInfo target : app.getPackageManager().getInstalledApplications(0))
          publishVisibility(app, target.packageName);
      } catch (RuntimeException ignored) { /* Policy remains unavailable: fail closed. */ }
    }, "ct-visibility").start();
  }
  static void publishVisibility(Context context, String packageName) {
    if (packageName == null) return;
    try {
      context.grantUriPermission(packageName, Uri.parse("content://dev.iqoo.capture.ct/status"),
          Intent.FLAG_GRANT_READ_URI_PERMISSION);
    } catch (RuntimeException ignored) { /* A removed/hidden app cannot receive a grant. */ }
  }
  public boolean onCreate() { return true; }
  public Bundle call(String method, String arg, Bundle extras) {
    return "status".equals(method) ? status(getContext()) : new Bundle();
  }
  /** Mirrors status() into system properties, readable by any app regardless of its
   * <queries> manifest declarations (unlike this provider itself - see CtHook.withPolicy).
   * Requires root; best effort, like the rest of this fail-closed policy surface. */
  static void publishProps(Context context) {
    Bundle status = status(context);
    String sha256 = status.getString("sha256", "");
    boolean pinBypass = status.getBoolean("pinBypass", false);
    new Thread(() -> {
      try {
        String cmd = "setprop debug.mitmy.sha256 '" + sha256 + "'; setprop debug.mitmy.pinbypass '"
            + (pinBypass ? "1" : "") + "'";
        // IQOOSu's per-app root broker (app/src/main/assets/App root access), not a bare su
        // binary - this device hides root from unprivileged callers via susfs.
        new ProcessBuilder("/data/adb/iqoosu/app-su", "-c", cmd).redirectErrorStream(true).start().waitFor();
      } catch (Exception ignored) { /* Root unavailable: properties stay at their last value. */ }
    }, "mitmy-props").start();
  }
  static Bundle status(Context context) {
    Bundle result = new Bundle();
    if (context == null) return result;
    if (!CaptureService.running || CaptureService.busy) return result;
    android.content.SharedPreferences prefs = context.getSharedPreferences("settings", 0);
    if (!prefs.getBoolean("ctCompatibility", false) && !prefs.getBoolean("pinBypass", false))
      return result;
    try {
      String hash = CaptureService.read(new File(CaptureService.dir(context), "fingerprint.txt")).trim();
      if (hash.matches("[0-9a-fA-F]{64}")) {
        if (prefs.getBoolean("ctCompatibility", false)) result.putString("sha256", hash);
        if (prefs.getBoolean("pinBypass", false)) result.putBoolean("pinBypass", true);
      }
    } catch (Exception ignored) { }
    return result;
  }
  public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
  public String getType(Uri u) { return null; }
  public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException("Read only"); }
  public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException("Read only"); }
  public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException("Read only"); }
}
