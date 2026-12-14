package dev.iqoo.capture;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Private, bounded IPC for the native VPN engine's socket-owner lookups. */
final class ConnectionOwners implements Closeable {
  private final LocalServerSocket server;
  private final ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 4, 10, TimeUnit.SECONDS,
      new ArrayBlockingQueue<>(32));
  private final Set<LocalSocket> clients = ConcurrentHashMap.newKeySet();
  private final Context context;
  private final String token;
  private volatile boolean closed;

  ConnectionOwners(Context context, String socket, String token) throws IOException {
    this.context = context; this.token = token;
    server = new LocalServerSocket(socket);
    new Thread(this::accept, "Connection owners").start();
  }
  private void accept() {
    while (!closed) {
      try {
        LocalSocket s = server.accept(); clients.add(s);
        try { pool.execute(() -> lookup(s)); }
        catch (RejectedExecutionException e) { clients.remove(s); s.close(); }
      } catch (IOException e) { if (!closed) close(); }
    }
  }
  private void lookup(LocalSocket socket) {
    try (LocalSocket s = socket) {
      s.setSoTimeout(1000);
      if (s.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      int v;
      while ((v = s.getInputStream().read()) != -1 && v != '\n' && line.size() < 2048) line.write(v);
      if (line.size() >= 2048) return;
      JSONObject q = new JSONObject(line.toString("UTF-8"));
      if (!token.equals(q.optString("token"))) return;
      JSONObject result = new JSONObject().put("uid", -1).put("reason", "Owner unavailable");
      try {
        if (Build.VERSION.SDK_INT < 29) result.put("reason", "Requires Android 10 or newer");
        else {
          int protocol = q.getInt("protocol");
          if (protocol != 6 && protocol != 17) return;
          // Both addresses come from the TUN's numeric socket tuple, never DNS.
          int uid = context.getSystemService(ConnectivityManager.class).getConnectionOwnerUid(protocol,
              new InetSocketAddress(InetAddress.getByName(q.getString("sourceIp")), q.getInt("sourcePort")),
              new InetSocketAddress(InetAddress.getByName(q.getString("destinationIp")), q.getInt("destinationPort")));
          result.put("uid", uid);
          if (uid >= 0) {
            PackageManager pm = context.getPackageManager();
            String[] packages = pm.getPackagesForUid(uid);
            ArrayList<String> labels = new ArrayList<>();
            if (packages != null) {
              Arrays.sort(packages);
              for (String pkg : packages) {
                try { labels.add(pm.getApplicationLabel(pm.getApplicationInfo(pkg,0)).toString()); }
                catch (PackageManager.NameNotFoundException e) { labels.add(pkg); }
              }
              result.put("package", String.join(", ", packages));
            }
            result.put("name", labels.isEmpty() ? "UID " + uid : String.join(" / ", labels));
            result.put("reason", packages != null && packages.length > 1 ? "Shared UID; app cannot be distinguished" : "Android VPN socket owner");
          }
        }
      } catch (SecurityException e) { result.put("reason", "VPN owner access unavailable"); }
      catch (Exception e) { result.put("reason", "Socket owner lookup unavailable"); }
      s.getOutputStream().write((result.toString()+"\n").getBytes(StandardCharsets.UTF_8));
    } catch (Exception ignored) {
    } finally { clients.remove(socket); }
  }
  public void close() {
    closed = true;
    try { server.close(); } catch (IOException ignored) {}
    for (LocalSocket s : clients) { try { s.close(); } catch (IOException ignored) {} }
    pool.shutdownNow();
  }
}
