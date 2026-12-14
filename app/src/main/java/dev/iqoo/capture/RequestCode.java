package dev.iqoo.capture;

import java.util.*;

/** Portable request exports. Body bytes are kept intact, including compressed payloads. */
public final class RequestCode {
  public static String literal(String s) {
    StringBuilder out = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\' || c == '"') out.append('\\').append(c);
      else if (c < 32 || c == 127) out.append(String.format(Locale.ROOT, "\\u%04x", (int)c));
      else out.append(c);
    }
    return out.append('"').toString();
  }

  public static Map<String,List<String>> clean(Map<String,List<String>> headers) {
    Set<String> skip = new HashSet<>(Arrays.asList("content-length", "transfer-encoding", "connection",
        "proxy-connection", "keep-alive", "proxy-authorization", "proxy-authenticate", "te", "trailer", "upgrade"));
    for (Map.Entry<String,List<String>> h : headers.entrySet())
      if (h.getKey().equalsIgnoreCase("connection"))
        for (String v : h.getValue()) for (String k : v.split(",")) skip.add(k.trim().toLowerCase(Locale.ROOT));
    Map<String,List<String>> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (Map.Entry<String,List<String>> h : headers.entrySet()) {
      if (!h.getKey().startsWith(":") && !skip.contains(h.getKey().toLowerCase(Locale.ROOT)))
        out.computeIfAbsent(h.getKey(), k -> new ArrayList<>()).addAll(h.getValue());
    }
    return out;
  }

  public static String python(String method, String url, Map<String,List<String>> headers, String base64) {
    StringBuilder s = new StringBuilder("# pip install requests\n# TLS verification stays enabled. Redirects are returned without following them.\n"
        + "# requests uses HTTP/1.1. Repeated headers are joined; use Go for separate values.\n"
        + "import base64\nimport requests\n\nheaders = {\n");
    for (Map.Entry<String,List<String>> h : clean(headers).entrySet())
      s.append("    ").append(literal(h.getKey())).append(": ")
          .append(literal(String.join(h.getKey().equalsIgnoreCase("cookie") ? "; " : ", ", h.getValue()))).append(",\n");
    s.append("}\nbody = base64.b64decode(").append(literal(base64)).append(")\n\n")
        .append("response = requests.request(\n    method=").append(literal(method))
        .append(",\n    url=").append(literal(url))
        .append(",\n    headers=headers,\n    data=body,\n    timeout=30,\n    allow_redirects=False,\n)\n")
        .append("print(response.status_code)\nprint(dict(response.headers))\nprint(response.text)\n");
    return s.toString();
  }

  public static String golang(String method, String url, Map<String,List<String>> headers, String base64) {
    StringBuilder s = new StringBuilder("package main\n\nimport (\n    \"bytes\"\n    \"encoding/base64\"\n    \"fmt\"\n    \"io\"\n    \"log\"\n    \"net/http\"\n    \"os\"\n    \"time\"\n)\n\n"
        + "// net/http negotiates HTTP/1.1 or HTTP/2. TLS verification stays enabled.\nfunc main() {\n")
        .append("    body, err := base64.StdEncoding.DecodeString(").append(literal(base64)).append(")\n    if err != nil { log.Fatal(err) }\n")
        .append("    req, err := http.NewRequest(").append(literal(method)).append(", ").append(literal(url))
        .append(", bytes.NewReader(body))\n    if err != nil { log.Fatal(err) }\n");
    for (Map.Entry<String,List<String>> h : clean(headers).entrySet()) {
      for (String v : h.getValue()) {
        if (h.getKey().equalsIgnoreCase("host")) s.append("    req.Host = ").append(literal(v)).append("\n");
        else s.append("    req.Header.Add(").append(literal(h.getKey())).append(", ").append(literal(v)).append(")\n");
      }
    }
    return s.append("    client := &http.Client{Timeout: 30 * time.Second, CheckRedirect: func(req *http.Request, via []*http.Request) error { return http.ErrUseLastResponse }}\n")
        .append("    res, err := client.Do(req)\n    if err != nil { log.Fatal(err) }\n    defer res.Body.Close()\n")
        .append("    fmt.Println(res.Status)\n    if err := res.Header.Write(os.Stdout); err != nil { log.Fatal(err) }\n")
        .append("    if _, err := io.Copy(os.Stdout, res.Body); err != nil { log.Fatal(err) }\n}\n").toString();
  }
}
