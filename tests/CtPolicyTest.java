import dev.iqoo.capture.CtPolicy;
import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;

public final class CtPolicyTest {
  static void check(boolean value, String name) {
    if (!value) throw new AssertionError(name);
    System.out.println("PASS " + name);
  }
  public static void main(String[] args) throws Exception {
    X509Certificate ca;
    try (var in = Files.newInputStream(Path.of(args[0]))) {
      ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
    String hex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ca.getEncoded()));
    check(CtPolicy.matches(List.of(ca, ca), hex), "exact root");
    check(CtPolicy.matches(List.of(ca, ca), hex.toUpperCase(Locale.ROOT)), "case independent hash");
    check(!CtPolicy.matches(List.of(ca, ca), "00".repeat(32)), "different root rejected");
    check(!CtPolicy.matches(List.of(ca, ca), "invalid"), "malformed policy rejected");
    check(!CtPolicy.matches(List.of(ca, ca), null), "disabled policy rejected");
    check(!CtPolicy.matches(List.of(), hex), "empty chain rejected");
    check(!CtPolicy.matches(null, hex), "missing chain rejected");
    check(!CtPolicy.matches(List.of(ca), hex), "leaf-only chain rejected");
    check(!CtPolicy.matches(List.of(ca, "not a certificate"), hex), "invalid chain rejected");
    try (var in = Files.newInputStream(Path.of(args[1]))) {
      X509Certificate leaf = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
      String leafHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded()));
      check(leaf.getBasicConstraints() < 0, "non-CA fixture");
      check(!CtPolicy.matches(List.of(ca, leaf), leafHash), "non-CA root rejected");
    }
  }
}
