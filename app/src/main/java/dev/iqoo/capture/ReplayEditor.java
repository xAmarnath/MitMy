package dev.iqoo.capture;


import android.graphics.Typeface;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import org.json.*;

/** A single explicit request, with a rotation-safe draft and no automatic resubmission. */
final class ReplayEditor {
  final MainActivity a;
  ThemeDialog dialog;
  String heldId = "";
  boolean replaceBody;
  boolean loadingBody, bodyTruncated, bodyLoadFailed, compressedBody;
  EditText method, url, headers, body;
  Button encoding, transport, send;
  TextView feedback;
  boolean base64, sending;
  volatile boolean closed;
  volatile HttpURLConnection connection;
  String protocol = "auto";

  ReplayEditor(MainActivity a) { this.a = a; }

  boolean isShowing() { return dialog != null && dialog.isShowing(); }

  void openHeld(JSONObject flow) { heldId = flow.optString("id"); open(flow); }

  void open(JSONObject flow) {
    try {
      JSONObject b = flow.optJSONObject("request");
      if (heldId.isEmpty() && b != null && b.optBoolean("truncated")) {
        a.notice("Incomplete request", "Recapture with a larger body limit before replaying this request."); return;
      }
      Map<String,List<String>> hs = RequestCode.clean(MainActivity.requestHeaders(flow));
      hs.remove("Host"); // Recompute authority from the editable URL unless explicitly supplied.
      StringBuilder h = new StringBuilder();
      for (Map.Entry<String,List<String>> e : hs.entrySet()) for (String v : e.getValue()) h.append(e.getKey()).append(": ").append(v).append('\n');
      String raw = !heldId.isEmpty() || b == null ? "" : b.optString("base64");
      byte[] data = Base64.getDecoder().decode(raw);
      String text;
      try {
        text = decodeText(data);
        if (hs.containsKey("Content-Encoding") || text.indexOf('\0') >= 0) throw new Exception();
        base64 = false;
      } catch (Exception e) { text = raw; base64 = true; }
      restore(new JSONObject().put("method", flow.optString("method", "GET")).put("url", flow.optString("url"))
          .put("headers", h.toString()).put("body", text).put("base64", base64).put("protocol", "auto").put("heldId", heldId)
          .put("loadingBody", !heldId.isEmpty()).put("compressedBody", hs.containsKey("Content-Encoding")));
    } catch (Exception e) { a.notice("Cannot prepare replay", e.getMessage()); }
  }

  static String decodeText(byte[] bytes) throws CharacterCodingException {
    return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
  }

  EditText field(LinearLayout parent, String label, String value, int lines) {
    parent.addView(a.text(label, 12, a.MUTED, true)); a.gap(parent, 6);
    EditText e = a.input(value);
    e.setContentDescription(label); e.setSelectAllOnFocus(false);
    e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        | (lines > 1 ? android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
    e.setSingleLine(lines == 1); e.setMinLines(lines); e.setMaxLines(lines == 1 ? 1 : lines + 2);
    e.setVerticalScrollBarEnabled(lines > 1); e.setGravity(lines == 1 ? Gravity.CENTER_VERTICAL : Gravity.TOP);
    e.setTextSize(13); a.pad(e, 12, 12); e.setBackground(a.bg(a.BG, 12));
    e.setHintTextColor(a.MUTED);
    if (lines > 1) {
      e.setTypeface(Typeface.MONOSPACE);
      // Code and Base64 can contain megabyte-long lines. Avoid paragraph
      // reflow on every edit; scroll long lines horizontally without truncation.
      e.setHorizontallyScrolling(true);
      e.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
      e.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
    }
    parent.addView(e, a.lp(-1, -2)); a.gap(parent, 14); return e;
  }

  void restore(JSONObject d) {
    heldId = d.optString("heldId"); replaceBody = d.optBoolean("replaceBody");
    loadingBody = d.optBoolean("loadingBody"); bodyTruncated = d.optBoolean("bodyTruncated");
    bodyLoadFailed = d.optBoolean("bodyLoadFailed"); compressedBody = d.optBoolean("compressedBody");
    base64 = d.optBoolean("base64"); protocol = d.optString("protocol", "auto");
    LinearLayout form = a.col(); a.pad(form, 2, 4);
    method = field(form, "Method", d.optString("method", "GET"), 1);
    url = field(form, "URL", d.optString("url"), 1);
    url.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    headers = field(form, "Headers · one per line", d.optString("headers"), 3);
    LinearLayout options = a.row();
    encoding = a.button(base64 ? "Body: Base64" : "Body: UTF-8", false, this::switchEncoding);
    transport = a.button(heldId.isEmpty() ? protocolLabel() : (replaceBody ? "Keep original" : "Replace body"), false, () -> {
      if (!heldId.isEmpty()) {
        if (bodyLoadFailed) { loadHeldBody(); return; }
        replaceBody = !replaceBody;
        if (replaceBody && bodyTruncated) {
          body.setText(""); bodyTruncated = false;
          feedback.setText("Enter a complete replacement body (up to 1 MiB).");
        }
        updateBodyMode(); return;
      }
      a.themedChoices("Replay transport", new String[]{"Auto · HTTP/2 or HTTP/1.1", "HTTP/1.1", "HTTP/3 · QUIC"},
          protocol.equals("auto") ? 0 : protocol.equals("http1") ? 1 : 2, i -> {
        protocol = new String[]{"auto", "http1", "http3"}[i]; transport.setText(protocolLabel());
      });
    });
    options.addView(encoding, new LinearLayout.LayoutParams(0, a.dp(48), 1));
    LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(0, a.dp(48), 1); op.leftMargin = a.dp(8);
    options.addView(transport, op); form.addView(options); a.gap(form, 14);
    body = field(form, "Body", d.optString("body"), 5);
    body.setHint(loadingBody ? "Loading original body…" : "Request body (empty is allowed)");
    updateBodyMode();
    a.action(form, "Format JSON", () -> {
      if (sending || (!heldId.isEmpty() && !replaceBody)) return;
      if (base64) { body.setError("Switch to UTF-8 to format JSON"); return; }
      try {
        String value = body.getText().toString().trim();
        body.setText(value.startsWith("[") ? new JSONArray(value).toString(2) : new JSONObject(value).toString(2));
      } catch (Exception e) { body.setError("Body is not a JSON object or array"); }
    });
    a.gap(form, 12);
    a.paragraph(form, !heldId.isEmpty() ? "Edit the original URL, method, headers and body, then forward once to the original app. Binary or compressed bodies use Base64. Up to 1 MiB can be edited; match Content-Encoding to the bytes you send." : "Sends once and saves a new exchange. Redirects stay visible. 30-second timeout; up to 1 MiB request body. Compressed bodies use Base64 with their original encoding header.");
    feedback = a.text(d.optBoolean("sending") ? "The previous send was interrupted. Check Traffic before sending again." : "", 12, a.MUTED, false);
    feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    a.gap(form, 10); form.addView(feedback);
    ScrollView scroll = new ScrollView(a); scroll.setFillViewport(true); scroll.addView(form);
    dialog = new ThemeDialog(a, heldId.isEmpty() ? "Edit & replay" : "Edit & forward", 760);
    dialog.body(scroll); dialog.action("Close", false, dialog::dismiss);
    send = dialog.action(heldId.isEmpty() ? "Send request" : "Forward", true, this::send);
    dialog.setOnDismissListener(x -> close()); dialog.show();
    updateBodyMode();
    if (loadingBody) loadHeldBody();
    else if (bodyLoadFailed) feedback.setText("Original body could not be loaded. Retry loading, or close to forward unchanged.");
    else if (bodyTruncated) feedback.setText("Preview only: body exceeds 1 MiB. Forward keeps the full original; Replace body starts a new complete body.");
  }

  void updateBodyMode() {
    if (heldId.isEmpty() || body == null) return;
    body.setEnabled(replaceBody && !sending && !loadingBody); encoding.setEnabled(body.isEnabled());
    body.setAlpha(replaceBody ? 1f : .65f);
    transport.setText(bodyLoadFailed ? "Retry loading" : replaceBody ? "Keep original" : "Replace body");
    transport.setEnabled(!sending && !loadingBody);
    if (send != null) send.setEnabled(!sending && !loadingBody && !bodyLoadFailed);
  }

  void loadHeldBody() {
    loadingBody = true; bodyLoadFailed = false; updateBodyMode();
    feedback.setText("Loading original request body…");
    new Thread(() -> {
      JSONObject result = null; String error = null;
      HttpURLConnection c = null;
      try {
        JSONObject ready = new JSONObject(CaptureService.read(new File(CaptureService.dir(a), "ready.json")));
        JSONObject config = new JSONObject(CaptureService.read(new File(CaptureService.dir(a), "config.json")));
        c = (HttpURLConnection)new URL("http://127.0.0.1:" + ready.getInt("port") + "/held-body").openConnection();
        connection = c;
        if (closed) throw new IOException("Editor closed");
        c.setConnectTimeout(3000); c.setReadTimeout(9000); c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + config.getString("token"));
        c.setRequestProperty("Content-Type", "application/json");
        byte[] bytes = new JSONObject().put("id", heldId).toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
        int code = c.getResponseCode();
        try (InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream()) {
          String response = in == null ? "No response" : new String(MainActivity.readAll(in), StandardCharsets.UTF_8);
          if (code != 200) throw new IOException(response.trim());
          result = new JSONObject(response);
        }
      } catch (Exception e) { error = e.getMessage(); }
      finally { if (c != null) c.disconnect(); connection = null; }
      final JSONObject loaded = result; final String failure = error;
      a.runOnUiThread(() -> {
        if (closed || a.isDestroyed()) return;
        loadingBody = false;
        if (loaded == null) {
          bodyLoadFailed = true;
          feedback.setText("Could not load original body: " + failure + "\nRetry, or close to forward unchanged. An incomplete client upload may require retrying in its app.");
        } else applyHeldBody(loaded);
        updateBodyMode();
      });
    }, "MITMy-held-body").start();
  }

  void applyHeldBody(JSONObject loaded) {
    String raw = loaded.optString("base64"), value;
    base64 = compressedBody;
    try {
      value = decodeText(Base64.getDecoder().decode(raw));
      if (compressedBody || value.indexOf('\0') >= 0) throw new Exception();
    } catch (Exception e) { value = raw; base64 = true; }
    body.setText(value); body.setHint("Request body (empty is allowed)");
    encoding.setText(base64 ? "Body: Base64" : "Body: UTF-8");
    bodyTruncated = loaded.optBoolean("truncated"); replaceBody = !bodyTruncated;
    feedback.setText(bodyTruncated ? "Preview only: body exceeds 1 MiB. Forward keeps the full original; Replace body starts a new complete body."
        : loaded.optInt("bytes") + " bytes loaded · ready to edit" );
  }

  String protocolLabel() { return protocol.equals("http3") ? "HTTP/3" : protocol.equals("http1") ? "HTTP/1.1" : "Auto HTTP"; }

  JSONObject draft() {
    JSONObject d = new JSONObject();
    try { d.put("method", method.getText().toString()).put("url", url.getText().toString()).put("headers", headers.getText().toString())
        .put("body", body.getText().toString()).put("base64", base64).put("protocol", protocol).put("sending", sending).put("heldId", heldId).put("replaceBody", replaceBody)
        .put("loadingBody", loadingBody).put("bodyTruncated", bodyTruncated).put("bodyLoadFailed", bodyLoadFailed).put("compressedBody", compressedBody); }
    catch (Exception ignored) {} return d;
  }

  void switchEncoding() {
    try {
      String value = body.getText().toString();
      body.setText(base64 ? decodeText(Base64.getDecoder().decode(value.replaceAll("\\s", "")))
          : Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
      base64 = !base64; encoding.setText(base64 ? "Body: Base64" : "Body: UTF-8");
    } catch (Exception e) { body.setError("Cannot convert these bytes to UTF-8; keep Base64 for binary data"); }
  }

  JSONObject validate() throws Exception {
    for(EditText field:new EditText[]{method,url,headers,body}) field.setError(null);
    String m = method.getText().toString().trim();
    if (!m.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || m.equalsIgnoreCase("CONNECT")) {
      method.setError("Enter a method such as GET, POST or PATCH; CONNECT is unsupported"); throw new Exception("Check the method");
    }
    String target = url.getText().toString().trim();
    try {
      URI u = new URI(target);
      if ((!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) || u.getHost() == null
          || u.getUserInfo() != null || u.getFragment() != null || u.getPort() > 65535 || u.getPort() == 0
          || (heldId.isEmpty() && protocol.equals("http3") && !u.getScheme().equals("https"))) throw new Exception();
    } catch (Exception e) { url.setError("Use an absolute HTTP(S) URL; HTTP/3 needs HTTPS"); throw new Exception("Check the URL"); }
    JSONObject hs = new JSONObject();
    for (String line : headers.getText().toString().split("\n")) {
      if (line.trim().isEmpty()) continue;
      int colon = line.indexOf(':');
      if (colon <= 0 || !line.substring(0, colon).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || line.indexOf('\r') >= 0) {
        headers.setError("Use Header-Name: value on each line"); throw new Exception("Check the headers");
      }
      String key = line.substring(0, colon), value = line.substring(colon + 1).trim();
      if (key.equalsIgnoreCase("upgrade")) { headers.setError("Upgraded streams cannot be replayed"); throw new Exception("Remove Upgrade"); }
      JSONArray values = hs.optJSONArray(key); if (values == null) { values = new JSONArray(); hs.put(key, values); } values.put(value);
    }
    if (!heldId.isEmpty() && !replaceBody) return new JSONObject().put("method", m).put("url", target).put("headers", hs);
    byte[] bytes;
    try { bytes = base64 ? Base64.getDecoder().decode(body.getText().toString().replaceAll("\\s", ""))
        : body.getText().toString().getBytes(StandardCharsets.UTF_8); }
    catch (Exception e) { body.setError("Invalid Base64 body"); throw new Exception("Check the body"); }
    if (bytes.length > 1048576) { body.setError("Maximum body size is 1 MiB"); throw new Exception("Body is too large"); }
    return new JSONObject().put("method", m).put("url", target).put("headers", hs)
        .put("base64", Base64.getEncoder().encodeToString(bytes)).put("protocol", protocol);
  }

  void send() {
    if (sending || loadingBody || bodyLoadFailed) return;
    JSONObject spec;
    try { spec = validate(); } catch (Exception e) { feedback.setText(e.getMessage()); for (EditText field : new EditText[]{method,url,headers,body}) if(field.getError()!=null){field.requestFocus();break;} return; }
    if (!CaptureService.running || CaptureService.busy) { feedback.setText("Start capture from Traffic before sending."); return; }
    if (!heldId.isEmpty()) {
      try {
        if (!replaceBody) spec.remove("base64");
        spec.remove("protocol"); spec = new JSONObject().put("id", heldId).put("edit", spec);
      } catch (JSONException e) { feedback.setText(e.getMessage()); return; }
    }
    final JSONObject payload = spec;
    sending = true; send.setEnabled(false); send.setText("Sending…"); feedback.setText("Sending one request…");
    for (View v : new View[]{method, url, headers, body, encoding, transport}) v.setEnabled(false);
    new Thread(() -> {
      JSONObject result = null; String error = null;
      try {
        JSONObject ready = new JSONObject(CaptureService.read(new File(CaptureService.dir(a), "ready.json")));
        JSONObject config = new JSONObject(CaptureService.read(new File(CaptureService.dir(a), "config.json")));
        HttpURLConnection c = (HttpURLConnection)new URL("http://127.0.0.1:" + ready.getInt("port") + (heldId.isEmpty() ? "/replay" : "/forward")).openConnection();
        connection = c;
        if (closed) throw new IOException("Editor closed");
        c.setConnectTimeout(3000); c.setReadTimeout(35000); c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + config.getString("token"));
        c.setRequestProperty("Content-Type", "application/json");
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8); c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
        int code = c.getResponseCode();
        try (InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream()) {
          String text = in == null ? "No result" : new String(MainActivity.readAll(in), StandardCharsets.UTF_8);
          if (code != 200) throw new IOException(text);
          result = new JSONObject(text);
        }
      } catch (Exception e) { error = "No completed result: " + e.getMessage() + "\nThe server may have received the request. Check Traffic before retrying."; }
      finally { if (connection != null) connection.disconnect(); connection = null; }
      final JSONObject done = result; final String failure = error;
      a.runOnUiThread(() -> {
        if (closed || a.isDestroyed()) return;
        sending = false;
        if (done != null) {
          dialog.dismiss();
          if (heldId.isEmpty()) a.detail = done;
          else { a.applyInterceptSnapshot(done); a.detail = null; a.tab = 0; }
          a.render(); a.loadFlows();
        }
        else {
          feedback.setText(failure); send.setEnabled(true); send.setText(heldId.isEmpty() ? "Send request" : "Forward");
          for (View v : new View[]{method, url, headers, body, encoding, transport}) v.setEnabled(true);
          updateBodyMode();
        }
      });
    }, "MITMy-replay").start();
  }

  void close() { closed = true; if (connection != null) connection.disconnect(); }
}
