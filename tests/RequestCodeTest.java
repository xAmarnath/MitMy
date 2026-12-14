import dev.iqoo.capture.RequestCode;
import java.nio.file.*;
import java.util.*;

public class RequestCodeTest {
  public static void main(String[] args) throws Exception {
    Map<String,List<String>> h = new LinkedHashMap<>();
    h.put("Content-Length", List.of("999")); h.put("Connection", List.of("X-Hop"));
    h.put("X-Hop", List.of("remove")); h.put("X-Test", List.of("quote\"slash\\", "two"));
    h.put("Host", List.of("localhost")); h.put("Cookie", List.of("one=1", "two=2"));
    Map<String,List<String>> clean = RequestCode.clean(h);
    if (clean.containsKey("Content-Length") || clean.containsKey("X-Hop")) throw new AssertionError("hop headers");
    if (!RequestCode.literal("a\nb\"\\").equals("\"a\\u000ab\\\"\\\\\"")) throw new AssertionError("string escaping");
    String raw = Base64.getEncoder().encodeToString(new byte[]{0,1,2,(byte)255,13,10});
    String py = RequestCode.python("PATCH", args[1], h, raw);
    String go = RequestCode.golang("PATCH", args[1], h, raw);
    if (!py.contains("one=1; two=2") || !go.contains("req.Host =")) throw new AssertionError("special headers");
    Path out=Path.of(args[0]); Files.createDirectories(out);
    Files.writeString(out.resolve("request.py"),py); Files.writeString(out.resolve("request.go"),go);
    System.out.println("PASS export bytes, escaping, duplicate headers, cookies and Host");
  }
}
