package dev.iqoo.capture;

import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.List;

/** Pure matching policy; it does not replace certificate-chain or hostname validation. */
public final class CtPolicy {
  public static boolean matches(List<?> chain, String fingerprint) {
    if (chain == null || chain.size() < 2 || fingerprint == null
        || !fingerprint.matches("[0-9a-fA-F]{64}")) return false;
    Object last = chain.get(chain.size() - 1);
    if (!(last instanceof X509Certificate)) return false;
    try {
      X509Certificate root = (X509Certificate) last;
      if (root.getBasicConstraints() < 0) return false;
      byte[] actual = MessageDigest.getInstance("SHA-256").digest(root.getEncoded());
      byte[] expected = new byte[32];
      for (int i = 0; i < expected.length; i++)
        expected[i] = (byte) Integer.parseInt(fingerprint.substring(i * 2, i * 2 + 2), 16);
      return MessageDigest.isEqual(actual, expected);
    } catch (Exception ignored) { return false; }
  }
}
