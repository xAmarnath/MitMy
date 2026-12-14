package dev.iqoo.capture;

import android.app.*;
import android.content.*;
import android.net.*;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public class CaptureService extends VpnService {
  public static volatile String state = "Stopped", error = "";
  public static volatile boolean running = false, busy = false;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private volatile boolean destroyed;
  private Process engine;
  private ParcelFileDescriptor tun;
  private LocalServerSocket bridge;
  private ConnectionOwners owners;
  private final BroadcastReceiver packageChanges = new BroadcastReceiver() {
    public void onReceive(Context context, Intent intent) {
      if (intent.getData() != null)
        CtPolicyProvider.publishVisibility(context, intent.getData().getSchemeSpecificPart());
    }
  };

  @Override public void onCreate() {
    super.onCreate();
    IntentFilter packages = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
    packages.addAction(Intent.ACTION_PACKAGE_REPLACED);
    packages.addDataScheme("package");
    if (android.os.Build.VERSION.SDK_INT >= 33)
      registerReceiver(packageChanges, packages, Context.RECEIVER_NOT_EXPORTED);
    else registerReceiver(packageChanges, packages);
  }

  static File dir(Context c) {
    return new File(c.getFilesDir(), "capture");
  }

  static String read(File f) throws IOException {
    return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
  }

  static void write(File f, String s) throws IOException {
    Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  static String binary(Context c) {
    return c.getApplicationInfo().nativeLibraryDir + "/libcapture.so";
  }

  static synchronized void initCA(Context c) throws Exception {
    File d = dir(c);
    d.mkdirs();
    initDirectory(c, d);
  }

  static void initDirectory(Context c, File d) throws Exception {
    Process p =
        new ProcessBuilder(binary(c), "--init", d.getAbsolutePath())
            .redirectErrorStream(true)
            .redirectOutput(new File(d, "init.log"))
            .start();
    if (!p.waitFor(20, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new IOException("CA generation timed out");
    }
    if (p.exitValue() != 0) throw new IOException(read(new File(d, "init.log")));
  }

  static synchronized void regenerateCA(Context c, JSONObject profile) throws Exception {
    if (running || busy) throw new IOException("Stop capture before replacing its certificate");
    busy = true;
    try {
      File base = dir(c), next = new File(base, "authority-" + UUID.randomUUID());
      if (!next.mkdirs()) throw new IOException("Cannot prepare certificate directory");
      write(new File(next, "ca-profile.json"), profile.toString());
      initDirectory(c, next);
      File pointer = new File(base, "ca-active.new");
      write(pointer, next.getName());
      Files.move(pointer.toPath(), new File(base, "ca-active.txt").toPath(),
          java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      initCA(c);
    } finally { busy = false; }
  }

  @Override
  public int onStartCommand(Intent in, int flags, int id) {
    CtPolicyProvider.publishVisibility(this);
    if (in != null && "STOP".equals(in.getAction())) {
      busy = true;
      state = "Stopping";
      worker.execute(
          () -> {
            cleanup();
            state = "Stopped";
            error = "";
            busy = false;
            stopForeground(true);
            stopSelf();
          });
      return START_NOT_STICKY;
    }
    synchronized (CaptureService.class) {
      if (running || busy) return START_NOT_STICKY;
      busy = true;
    }
    state = "Starting";
    error = "";
    foreground();
    worker.execute(this::start);
    return START_NOT_STICKY;
  }

  private void foreground() {
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.createNotificationChannel(
        new NotificationChannel("capture", "Traffic capture", NotificationManager.IMPORTANCE_LOW));
    Intent open = new Intent(this, MainActivity.class);
    PendingIntent pi =
        PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    PendingIntent stop =
        PendingIntent.getService(
            this,
            1,
            new Intent(this, CaptureService.class).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification n =
        new Notification.Builder(this, "capture")
            .setSmallIcon(getResources().getIdentifier("ic_capture", "drawable", getPackageName()))
            .setContentTitle("MITMy")
            .setContentText("Local traffic inspection is running")
            .setContentIntent(pi)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
            .build();
    startForeground(21, n);
  }

  private void start() {
    try {
      initCA(this);
      SharedPreferences p = getSharedPreferences("settings", 0);
      String mode = p.getString("mode", "vpn");
      File d = dir(this);
      new File(d, "ready.json").delete();
      String token = UUID.randomUUID().toString() + UUID.randomUUID();
      JSONObject cfg = new JSONObject();
      cfg.put("dir", d.getAbsolutePath());
      cfg.put("token", token);
      cfg.put("mode", mode);
      cfg.put("proxyPort", p.getInt("proxyPort", 8088));
      cfg.put("captureUdp",p.getBoolean("captureUdp",true));
      cfg.put("http3", p.getBoolean("http3", true));
      cfg.put("udpBlockedApps", p.getString("udpBlockedApps", ""));
      cfg.put("blockUdpDns", !p.getBoolean("keepUdpDns", true));
      cfg.put("insecure", p.getBoolean("insecure", false));
      cfg.put("bodyLimit", p.getInt("bodyLimit", 262144));
      cfg.put("flowLimit", p.getInt("flowLimit", 3000));
      cfg.put("storageMiB", p.getInt("storageMiB", 512));
      cfg.put("intercept", p.getBoolean("intercept", false));
      cfg.put("ports", p.getString("ports", "80,443,8080,8443"));
      cfg.put("bypass", p.getString("bypass", ""));
      if (mode.equals("vpn")) {
        Builder b =
            new Builder()
                .setSession("MITMy")
                .setMtu(1500)
                .addAddress("10.91.0.1", 24)
                .addAddress("fd91:ca::1", 64)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer(p.getString("dns", "1.1.1.1"))
                .setBlocking(true);
        b.addDisallowedApplication(getPackageName());
        for (String pkg : p.getString("excluded", "").split(",")) {
          pkg = pkg.trim();
          if (!pkg.isEmpty() && !pkg.equals(getPackageName())) {
            b.addDisallowedApplication(pkg);
          }
        }
        tun = b.establish();
        if (tun == null) throw new IOException("VPN permission was revoked");
        String socket = "iqc-" + UUID.randomUUID();
        owners = new ConnectionOwners(this, socket + "-owners", token);
        cfg.put("ownerSocket", socket + "-owners");
        cfg.put("socket", socket);
        bridge = new LocalServerSocket(socket);
        final LocalServerSocket server = bridge;
        final FileDescriptor fd = tun.getFileDescriptor();
        Thread exchange =
            new Thread(
                () -> {
                  try (LocalSocket s = server.accept()) {
                    s.setSoTimeout(10000);
                    if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                      throw new IOException("Invalid VPN peer");
                    ByteArrayOutputStream line = new ByteArrayOutputStream();
                    int v;
                    while ((v = s.getInputStream().read()) != -1 && v != '\n' && line.size() < 128)
                      line.write(v);
                    if (!token.equals(line.toString("UTF-8")))
                      throw new IOException("VPN token mismatch");
                    s.setFileDescriptorsForSend(new FileDescriptor[] {fd});
                    s.getOutputStream().write(1);
                    s.getOutputStream().flush();
                  } catch (Exception ex) {
                    error = "VPN descriptor: " + ex.getMessage();
                  } finally {
                    try {
                      server.close();
                    } catch (Exception ignored) {
                    }
                  }
                },
                "VPN descriptor");
        exchange.start();
      }
      write(new File(d, "config.json"), cfg.toString());
      ProcessBuilder pb =
          new ProcessBuilder(binary(this), "--config", new File(d, "config.json").getAbsolutePath())
              .redirectErrorStream(true)
              .redirectOutput(new File(d, "engine.log"));
      pb.environment()
          .put("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts");
      engine = pb.start();
      Process launched = engine;
      long until = System.currentTimeMillis() + 20000;
      while (!new File(d, "ready.json").isFile()
          && !destroyed
          && launched.isAlive()
          && System.currentTimeMillis() < until) Thread.sleep(100);
      if (destroyed || !launched.isAlive() || !new File(d, "ready.json").isFile())
        throw new IOException(read(new File(d, "engine.log")));
      running = true;
      busy = false;
      state = mode.equals("vpn") ? "VPN capturing" : "Proxy listening";
      CtPolicyProvider.publishProps(this);
      new Thread(
              () -> {
                try {
                  int code = launched.waitFor();
                  worker.execute(
                      () -> {
                        if (engine == launched) {
                          cleanup();
                          state = "Stopped";
                          error = "Engine exited (" + code + "). " + tailLog();
                          stopForeground(true);
                          stopSelf();
                        }
                      });
                } catch (InterruptedException | RejectedExecutionException ignored) {
                }
              },
              "Engine monitor")
          .start();
    } catch (Exception ex) {
      cleanup();
      error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
      state = "Could not start";
      busy = false;
      stopForeground(true);
      stopSelf();
    }
  }

  private String tailLog() {
    try {
      String s = read(new File(dir(this), "engine.log"));
      return s.substring(Math.max(0, s.length() - 1200));
    } catch (Exception e) {
      return "";
    }
  }

  private void cleanup() {
    if (owners != null) owners.close();
    owners = null;
    Process p = engine;
    engine = null;
    if (p != null) p.destroyForcibly();
    if (bridge != null)
      try {
        bridge.close();
      } catch (Exception ignored) {
      }
    bridge = null;
    if (tun != null)
      try {
        tun.close();
      } catch (Exception ignored) {
      }
    tun = null;
    running = false;
    busy = false;
    new File(dir(this), "ready.json").delete();
    CtPolicyProvider.publishProps(this);
  }

  @Override
  public void onRevoke() {
    worker.execute(
        () -> {
          cleanup();
          state = "VPN revoked";
          error = "Another VPN or Android disconnected capture.";
          stopForeground(true);
          stopSelf();
        });
  }

  @Override
  public void onDestroy() {
    destroyed = true;
    unregisterReceiver(packageChanges);
    worker.execute(this::cleanup);
    worker.shutdown();
    super.onDestroy();
  }
}
