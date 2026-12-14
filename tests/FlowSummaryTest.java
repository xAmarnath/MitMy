package dev.iqoo.capture;

import org.json.JSONObject;

/** Runs with Android's real org.json using app_process; no app data is needed. */
public class FlowSummaryTest {
  static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  public static void main(String[] args) throws Exception {
    String saved = "{\"protocol\":\"UDP\",\"destinationPort\":53,"
        + "\"packet\":{\"direction\":\"sent\",\"decodedProtocol\":\"DNS\",\"decoded\":\"payload\"},"
        + "\"request\":{\"bytes\":47,\"truncated\":true,\"text\":\"payload\",\"base64\":\"YWJj\"},"
        + "\"response\":{\"bytes\":0,\"truncated\":false,\"text\":\"\"}}";
    JSONObject summary = MainActivity.flowSummary(new JSONObject(saved));
    check(MainActivity.packetSummary(summary).equals("sent \u00b7 port 53 \u00b7 47 bytes"),
        "Stopped capture must render the real UDP packet size");
    check(summary.getJSONObject("request").getBoolean("truncated"), "Truncation retained");
    check(summary.getJSONObject("request").length() == 2, "Large body fields removed");
    check(!summary.getJSONObject("packet").has("decoded"), "Large decoded packet removed");
    check(summary.getJSONObject("packet").getString("decodedProtocol").equals("DNS"),
        "Packet protocol retained");
    check(new JSONObject(saved).getJSONObject("request").getString("base64").equals("YWJj"),
        "Saved payload still available to detail loading");

    JSONObject live = new JSONObject(saved);
    live.put("request", new JSONObject("{\"bytes\":47,\"truncated\":true}"));
    check(MainActivity.packetSummary(MainActivity.flowSummary(live))
        .equals(MainActivity.packetSummary(summary)), "Live and stopped summaries agree");

    for (String body : new String[] {null, "null", "{}", "\"invalid\""}) {
      JSONObject incomplete = new JSONObject(saved);
      if (body == null) incomplete.remove("request");
      else incomplete.put("request", new org.json.JSONTokener(body).nextValue());
      check(MainActivity.packetSummary(MainActivity.flowSummary(incomplete))
          .endsWith("size unavailable"), "Missing body must not crash or claim zero bytes");
    }
    JSONObject empty = new JSONObject(saved);
    empty.getJSONObject("request").put("bytes", 0);
    check(MainActivity.packetSummary(MainActivity.flowSummary(empty)).endsWith("0 bytes"),
        "Empty datagrams are distinct from missing data");
    JSONObject http = new JSONObject("{\"protocol\":\"HTTP/2\",\"request\":{\"bytes\":4},"
        + "\"response\":{\"bytes\":8,\"text\":\"payload\"}}");
    MainActivity.flowSummary(http);
    check(!http.has("packet") && http.getJSONObject("response").getLong("bytes") == 8,
        "HTTP rows retain metadata without becoming UDP");
    System.out.println("PASS: UDP saved/live sizes, compact bodies, missing/null/malformed bodies, zero-byte UDP, HTTP");
  }
}
