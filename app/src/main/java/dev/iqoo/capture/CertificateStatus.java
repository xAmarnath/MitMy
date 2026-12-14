package dev.iqoo.capture;

import android.content.Context;
import java.io.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;

/** Checks the exact active CA in this process's Android trust store. */
final class CertificateStatus {
  String title, summary, details;
  boolean system, valid;

  static CertificateStatus read(Context context) throws Exception {
    CertificateStatus result = new CertificateStatus();
    X509Certificate ca;
    try (InputStream in = new FileInputStream(new File(CaptureService.dir(context), "ca.cer"))) {
      ca = (X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
    KeyStore store = KeyStore.getInstance("AndroidCAStore"); store.load(null);
    ArrayList<String> aliases = new ArrayList<>(); boolean user = false;
    for (Enumeration<String> e = store.aliases(); e.hasMoreElements();) {
      String alias = e.nextElement();
      if (!ca.equals(store.getCertificate(alias))) continue;
      aliases.add(alias); result.system |= alias.startsWith("system:"); user |= alias.startsWith("user:");
    }
    result.valid = true;
    try { ca.checkValidity(); } catch (CertificateException e) { result.valid = false; }
    result.title = result.system ? "Installed in system" : user ? "User store only" : aliases.isEmpty() ? "Not installed" : "Found in Android store";
    result.summary = (result.valid ? "Current CA is valid." : "Current CA is expired or not yet valid.")
        + " " + (result.system ? "Exact certificate matches Android's system store." : user ? "System trust is not installed." : "No system trust match for this CA.")
        + "\nChecked " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(new Date()) + " in MITMy's process.";
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(ca.getEncoded());
    StringBuilder fingerprint = new StringBuilder();
    for (byte b : digest) { if (fingerprint.length() > 0) fingerprint.append(':'); fingerprint.append(String.format(Locale.ROOT, "%02X", b & 255)); }
    result.details = ca.getSubjectX500Principal().getName() + "\n\nValid from: " + ca.getNotBefore() + "\nUntil: " + ca.getNotAfter()
        + "\nKey: " + ca.getPublicKey().getAlgorithm() + "\nSerial: " + ca.getSerialNumber().toString(16)
        + "\n\nAndroid aliases: " + (aliases.isEmpty() ? "None" : String.join(", ", aliases))
        + "\n\nSHA-256\n" + fingerprint + "\n\nOther apps may use private trust policies. Restart MITMy after changing system trust overlays to refresh its process view.";
    return result;
  }
}
