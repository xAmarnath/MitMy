package dev.iqoo.capture;

import android.os.Bundle;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.*;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Optional Vector/LSPosed module. Vector's user-selected scope controls injection. */
public final class CtHook implements IXposedHookLoadPackage {
  private static boolean installed;

  /** Live policy, read fresh per call site below; never cached across hooks.
   * Read via system properties, not a ContentProvider: many apps (e.g. ChatGPT) declare a
   * strict <queries> allowlist that excludes dev.iqoo.capture, which makes its provider
   * unresolvable to them under Android 11+ package visibility - System properties are a
   * global channel with no such restriction. MITMy (root-capable) publishes them; this
   * read side needs no privilege, just the hidden android.os.SystemProperties getter. */
  private interface PolicyUser {
    void use(Bundle policy, String pkgName);
  }
  private static String systemProperty(String key) {
    try {
      return (String) Class.forName("android.os.SystemProperties")
          .getMethod("get", String.class, String.class).invoke(null, key, "");
    } catch (Throwable error) {
      return "";
    }
  }
  private static volatile Bundle providerPolicy = new Bundle();
  private static volatile long providerPolicyAt;
  /** Fallback when root could not publish the properties (no IQOOSu app-root grant). */
  private static Bundle providerStatus() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - providerPolicyAt < 3000) return providerPolicy;
    try {
      android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
          .getMethod("currentApplication").invoke(null);
      if (app == null) return new Bundle();
      Bundle status = app.getContentResolver().call(
          android.net.Uri.parse("content://dev.iqoo.capture.ct"), "status", null, null);
      providerPolicy = status != null ? status : new Bundle();
    } catch (Throwable error) {
      providerPolicy = new Bundle();
    }
    providerPolicyAt = now;
    return providerPolicy;
  }
  private static void withPolicy(String pkgName, PolicyUser user) {
    String sha256 = systemProperty("debug.mitmy.sha256");
    boolean pinBypass = "1".equals(systemProperty("debug.mitmy.pinbypass"));
    if (sha256.isEmpty() && !pinBypass) {
      Bundle status = providerStatus();
      sha256 = status.getString("sha256", "");
      pinBypass = status.getBoolean("pinBypass", false);
    }
    if (sha256.isEmpty() && !pinBypass) return;
    Bundle policy = new Bundle();
    if (!sha256.isEmpty()) policy.putString("sha256", sha256);
    if (pinBypass) policy.putBoolean("pinBypass", true);
    user.use(policy, pkgName); // Read live on every call: stopping capture or disabling a switch revokes it.
  }

  /** Accepts anything; only installed in-process when pinBypass is live for this app. */
  private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
    public void checkClientTrusted(X509Certificate[] chain, String authType) { }
    public void checkServerTrusted(X509Certificate[] chain, String authType) { }
    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
  };

  public void handleLoadPackage(XC_LoadPackage.LoadPackageParam pkg) {
    if (installed || "android".equals(pkg.packageName) || "dev.iqoo.capture".equals(pkg.packageName)) return;
    boolean any = false;
    try {
      XposedHelpers.findAndHookMethod("com.android.org.conscrypt.ct.CertificateTransparency",
          null, "checkCT", List.class, byte[].class, byte[].class, String.class, new XC_MethodHook() {
        private volatile boolean reported;
        protected void beforeHookedMethod(MethodHookParam p) {
          withPolicy(pkg.packageName, (policy, name) -> {
            if (CtPolicy.matches((List<?>) p.args[0], policy.getString("sha256"))) {
              p.setResult(null); // Only CT. Conscrypt continues PKIX, hostname and pin checks.
              if (!reported) { reported = true; XposedBridge.log("MITMy: scoped CT compatibility used in " + name); }
            }
          });
        }
      });
      any = true;
    } catch (Throwable ignored) { XposedBridge.log("MITMy: platform CT hook unavailable in " + pkg.packageName); }

    // Platform-level TrustManager swap: hooks javax.net.ssl.SSLContext itself, not any
    // app-internal class, so it survives obfuscation/renaming across app updates. This is
    // the same class every custom TrustManager eventually gets handed to.
    try {
      XposedHelpers.findAndHookMethod(SSLContext.class, "init",
          KeyManager[].class, TrustManager[].class, java.security.SecureRandom.class, new XC_MethodHook() {
        private volatile boolean reported;
        protected void beforeHookedMethod(MethodHookParam p) {
          withPolicy(pkg.packageName, (policy, name) -> {
            if (!policy.getBoolean("pinBypass", false)) return;
            p.args[1] = new TrustManager[]{TRUST_ALL};
            if (!reported) { reported = true; XposedBridge.log("MITMy: scoped pin bypass (SSLContext) used in " + name); }
          });
        }
      });
      any = true;
    } catch (Throwable ignored) { XposedBridge.log("MITMy: SSLContext hook unavailable in " + pkg.packageName); }

    // okhttp3.CertificatePinner: most apps use OkHttp's default consumer ProGuard/R8
    // keep-rules, so this class name stays stable even when the app's own code is
    // obfuscated. check$okhttp is OkHttp's actual validation entry point.
    try {
      Class<?> pinner = XposedHelpers.findClass("okhttp3.CertificatePinner", pkg.classLoader);
      XC_MethodHook noop = new XC_MethodHook() {
        private volatile boolean reported;
        protected void beforeHookedMethod(MethodHookParam p) {
          withPolicy(pkg.packageName, (policy, name) -> {
            if (!policy.getBoolean("pinBypass", false)) return;
            p.setResult(null);
            if (!reported) { reported = true; XposedBridge.log("MITMy: scoped pin bypass (OkHttp) used in " + name); }
          });
        }
      };
      for (java.lang.reflect.Method m : pinner.getDeclaredMethods())
        if (("check".equals(m.getName()) || "check$okhttp".equals(m.getName())) && m.getParameterTypes().length > 0)
          XposedBridge.hookMethod(m, noop);
      any = true;
    } catch (Throwable ignored) { /* app does not use OkHttp, or it's fully obfuscated too */ }

    // Android's declarative Network Security Config <pin-set>: enforced by the framework
    // itself after the normal chain/hostname checks, independent of any custom TrustManager
    // or OkHttp. checkPins is the platform's own pin-match gate - stable across app updates
    // since it's framework code, not app code.
    try {
      XposedHelpers.findAndHookMethod("android.security.net.config.NetworkSecurityTrustManager",
          null, "checkPins", List.class, new XC_MethodHook() {
        private volatile boolean reported;
        protected void beforeHookedMethod(MethodHookParam p) {
          withPolicy(pkg.packageName, (policy, name) -> {
            if (!policy.getBoolean("pinBypass", false)) return;
            p.setResult(null);
            if (!reported) { reported = true; XposedBridge.log("MITMy: scoped pin bypass (NetworkSecurityConfig) used in " + name); }
          });
        }
      });
      any = true;
    } catch (Throwable ignored) { XposedBridge.log("MITMy: NetworkSecurityTrustManager hook unavailable in " + pkg.packageName); }

    if (any) { installed = true; XposedBridge.log("MITMy: hooks ready in " + pkg.packageName); }
  }
}
