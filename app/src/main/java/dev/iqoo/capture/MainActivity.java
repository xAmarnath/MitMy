package dev.iqoo.capture;

import android.app.*;
import android.content.*;
import android.content.ClipboardManager;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.Path;
import android.graphics.drawable.*;
import android.net.*;
import android.os.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public class MainActivity extends Activity {
  int BG = 0xff101116,
      CARD = 0xff1c1d25,
      LINE = 0xff30313e,
      FG = 0xfff0edf6,
      MUTED = 0xffaaa7b7,
      ACCENT = 0xffc5adff,
      GREEN = 0xff8cddb8,
      RED = 0xffffaaa9;
  int SOFT = 0xff292333;
  boolean light;
  ReplayEditor replayEditor;
  Typeface regular, semibold;
  LinearLayout shell, page, nav;
  TextView status, substatus, count, certStatus, certSummary;
  Button start, appFilterButton, clearButton;
  IconView interceptButton, forwardAllButton, filterButton;
  Button heldForwardButton;
  TextView filterSummary;
  LinearLayout filterPanel;
  boolean filtersExpanded, restoringScroll, resetScroll, trafficScrolling, pendingTrafficRefresh;
  final TrafficListState trafficPosition = new TrafficListState();
  TextView interceptStatus, heldStatus;
  boolean interceptEnabled, interceptKnown, interceptBusy;
  ArrayList<JSONObject> heldFlows = new ArrayList<>();
  TextView emptyTitle, emptyMessage;
  Button resetFilters;
  ListView list;
  EditText search;
  FlowAdapter adapter;
  final Handler ui = new Handler();
  final ExecutorService io = Executors.newSingleThreadExecutor();
  ArrayList<JSONObject> flows = new ArrayList<>(), filtered = new ArrayList<>();
  int tab = 0;
  String filter = "", protocol = "All", selectedApp = "", selectedAppLabel = "All apps";
  JSONObject detail;
  boolean resumed = false, loading = false, caReady = false;
  String lastState = "";
  SharedPreferences prefs;
  File pendingSave;
  String pendingType;
  boolean wide;
  final int VPN = 42, SAVE = 43;
  final Runnable tick =
      new Runnable() {
        public void run() {
          if (!resumed) return;
          updateStatus();
          if (!loading && (CaptureService.running || !lastState.equals(CaptureService.state))) {
            lastState = CaptureService.state;
            loadFlows();
          }
          ui.postDelayed(this, 1500);
        }
      };

  @Override
  public void onCreate(Bundle b) {
    prefs = getSharedPreferences("settings", 0);
    if (!prefs.getBoolean("retention3000", false)) {
      prefs.edit().putInt("flowLimit", 3000).putInt("storageMiB", 512)
          .putBoolean("retention3000", true).apply();
    }
    interceptEnabled = prefs.getBoolean("intercept", false);
    filtersExpanded = prefs.getBoolean("filtersExpanded", false);
    if (prefs.getBoolean("rememberFilters", true)) {
      filter = prefs.getString("trafficQuery", "");
      protocol = prefs.getString("trafficProtocol", "All");
      selectedApp = prefs.getString("trafficApp", "");
      selectedAppLabel = prefs.getString("trafficAppLabel", "All apps");
    }
    applyAppearance();
    super.onCreate(b);
    CtPolicyProvider.publishVisibility(this);
    prefs = getSharedPreferences("settings", 0);
    if (b != null) {
      tab = b.getInt("tab", 0);
      filtersExpanded = b.getBoolean("filtersExpanded", filtersExpanded);
      if (b.getBoolean("trafficPositionValid")) trafficPosition.remember(
          b.getString("trafficId", ""), b.getInt("trafficIndex"), b.getInt("trafficOffset"));
      filter = b.getString("filter", "");
      protocol = b.getString("protocol", "All");
      selectedApp = b.getString("selectedApp", "");
      selectedAppLabel = b.getString("selectedAppLabel", "All apps");
      try {
        if (b.containsKey("detail")) detail = new JSONObject(b.getString("detail"));
      } catch (JSONException ignored) {
      }
      if (b.containsKey("pendingSave")) pendingSave = new File(b.getString("pendingSave"));
      pendingType = b.getString("pendingType");
    }
    regular = Typeface.createFromAsset(getAssets(), "fonts/Poppins-Regular.ttf");
    semibold = Typeface.createFromAsset(getAssets(), "fonts/Poppins-SemiBold.ttf");
    getWindow().setStatusBarColor(BG);
    getWindow().setNavigationBarColor(BG);
    getWindow().getDecorView().setSystemUiVisibility(light ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
    render();
    io.execute(
        () -> {
          try {
            CaptureService.initCA(this);
            caReady = true;
            runOnUiThread(
                () -> {
                  updateStatus();
                  if (tab == 1) render();
                });
          } catch (Exception e) {
            runOnUiThread(() -> notice("Certificate setup failed", e.toString()));
          }
        });
    loadFlows();
    if (b != null && b.containsKey("replayDraftFile")) {
      try { File file = new File(getCacheDir(), new File(b.getString("replayDraftFile")).getName());
        JSONObject draft = new JSONObject(CaptureService.read(file)); file.delete();
        shell.post(() -> { replayEditor = new ReplayEditor(this); replayEditor.restore(draft); });
      } catch (Exception ignored) {}
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (replayEditor != null && replayEditor.isShowing()) {
      try {
        File file = File.createTempFile("request-draft-", ".json", getCacheDir());
        try (OutputStream stream = new FileOutputStream(file)) { stream.write(replayEditor.draft().toString().getBytes(StandardCharsets.UTF_8)); }
        out.putString("replayDraftFile", file.getName());
        File[] stale = getCacheDir().listFiles((dir, name) -> name.startsWith("request-draft-"));
        if (stale != null) for (File old : stale) if (old.lastModified() < System.currentTimeMillis() - 86400000L) old.delete();
      } catch (IOException e) { android.util.Log.w("MITMy", "Could not save request draft", e); }
    }
    rememberTrafficPosition();
    out.putBoolean("trafficPositionValid", trafficPosition.valid);
    out.putString("trafficId", trafficPosition.id);
    out.putInt("trafficIndex", trafficPosition.index);
    out.putInt("trafficOffset", trafficPosition.offset);
    out.putBoolean("filtersExpanded", filtersExpanded);
    out.putInt("tab", tab);
    out.putString("filter", filter);
    out.putString("protocol", protocol);
    out.putString("selectedApp", selectedApp);
    out.putString("selectedAppLabel", selectedAppLabel);
    if (detail != null) out.putString("detail", detail.toString());
    if (pendingSave != null) out.putString("pendingSave", pendingSave.getAbsolutePath());
    out.putString("pendingType", pendingType);
  }

  @Override
  public void onWindowFocusChanged(boolean focused) {
    super.onWindowFocusChanged(focused);
    if (focused && Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
      getWindow().getInsetsController().setSystemBarsAppearance(light ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS : 0,
          WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    resumed = true;
    ui.removeCallbacks(tick);
    ui.post(tick);
    if (tab == 1 && certStatus != null) refreshCertificateStatus();
    if (tab == 2) render();
  }

  @Override
  protected void onPause() {
    resumed = false;
    ui.removeCallbacks(tick);
    rememberFilters();
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    if (replayEditor != null) replayEditor.close();
    io.shutdown();
    super.onDestroy();
  }

  int dp(float n) {
    return (int) (n * getResources().getDisplayMetrics().density + .5f);
  }

  TextView text(String s, int size, int color, boolean bold) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setTypeface(bold ? semibold : regular);
    t.setIncludeFontPadding(false);
    return t;
  }

  LinearLayout col() {
    LinearLayout l = new LinearLayout(this);
    l.setOrientation(1);
    return l;
  }

  LinearLayout row() {
    LinearLayout l = new LinearLayout(this);
    l.setGravity(Gravity.CENTER_VERTICAL);
    return l;
  }

  GradientDrawable bg(int color, int radius) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radius));
    return d;
  }

  void ripple(View v, int color, int radius) {
    v.setBackground(
        new RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x30c5adff), bg(color, radius), null));
  }

  void pad(View v, int h, int a) {
    v.setPadding(dp(h), dp(a), dp(h), dp(a));
  }

  LinearLayout.LayoutParams lp(int w, int h) {
    return new LinearLayout.LayoutParams(w < 0 ? w : dp(w), h < 0 ? h : dp(h));
  }

  void gap(LinearLayout p, int h) {
    p.addView(new View(this), lp(1, h));
  }

  Button button(String s, boolean filled, Runnable action) {
    Button b = new Button(this);
    b.setText(s);
    b.setAllCaps(false);
    b.setTextSize(13);
    b.setTypeface(semibold);
    b.setIncludeFontPadding(false); b.setGravity(Gravity.CENTER); b.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
    b.setTextColor(filled ? (light ? Color.WHITE : BG) : ACCENT);
    b.setMinHeight(dp(48));
    b.setMinimumHeight(dp(48));
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    pad(b, 14, 6);
    ripple(b, filled ? ACCENT : SOFT, 16);
    b.setOnClickListener(v -> action.run());
    return b;
  }

  void applyAppearance() {
    String theme = prefs.getString("theme", "Dark");
    light = theme.equals("Light") || (theme.equals("System") &&
        (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES);
    if (light) {
      BG = 0xfff6f5fa; CARD = 0xffffffff; LINE = 0xffdedce7; FG = 0xff211e29;
      MUTED = 0xff625c70; ACCENT = 0xff6740b4; GREEN = 0xff20724c; RED = 0xffb32d3f; SOFT = 0xffeee7fa;
    }
    setTheme(getResources().getIdentifier(light ? "AppThemeLight" : "AppTheme", "style", getPackageName()));
  }

  static Map<String, List<String>> requestHeaders(JSONObject f) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    JSONObject h = f.optJSONObject("requestHeaders");
    if (h != null) for (Iterator<String> it = h.keys(); it.hasNext();) {
      String k = it.next(); List<String> values = new ArrayList<>(); JSONArray a = h.optJSONArray(k);
      if (a == null) values.add(h.optString(k));
      else for (int i = 0; i < a.length(); i++) values.add(a.optString(i));
      out.put(k, values);
    }
    return out;
  }

  void exportRequest(JSONObject f) {
    themedChoices("Export request", new String[]{
      "Copy cURL", "Copy Python · requests", "Copy Go · net/http", "Copy URL", "Share Python script", "Share Go source"
    }, -1, which -> {
      if (which == 3) { copy("URL", f.optString("url")); return; }
      JSONObject body = f.optJSONObject("request");
      if (body != null && body.optBoolean("truncated")) { notice("Incomplete body", "Recapture with a larger body limit before exporting executable code."); return; }
      if (which == 0) { copyCurl(f); return; }
      boolean python = which == 1 || which == 4;
      String raw = body == null ? "" : body.optString("base64");
      String code = python ? RequestCode.python(f.optString("method"), f.optString("url"), requestHeaders(f), raw)
          : RequestCode.golang(f.optString("method"), f.optString("url"), requestHeaders(f), raw);
      if (which >= 4) shareText(python ? "request.py" : "request.go", code);
      else copy(python ? "Python requests" : "Go net/http", code);
    });
  }

  IconView iconButton(String name, String description, Runnable action) {
    IconView icon = new IconView(name);
    icon.setContentDescription(description);
    icon.setTooltipText(description);
    icon.setFocusable(true);
    ripple(icon, name.equals("intercept") || name.equals("forward") ? Color.TRANSPARENT : BG, 14);
    icon.setOnClickListener(v -> action.run());
    return icon;
  }

  void rememberTrafficPosition() {
    if (list == null || restoringScroll || resetScroll || list.getChildCount() == 0) return;
    int first = list.getFirstVisiblePosition();
    if (first >= 0 && first < filtered.size()) trafficPosition.remember(
        filtered.get(first).optString("id"), first, list.getChildAt(0).getTop() - list.getPaddingTop());
  }

  void restoreTrafficPosition() {
    if (list == null || filtered.isEmpty()) return;
    ArrayList<String> ids = new ArrayList<>();
    for (JSONObject f : filtered) ids.add(f.optString("id"));
    int first = trafficPosition.resolve(ids, prefs.getBoolean("followNewest", true));
    ListView target = list;
    restoringScroll = true;
    target.setSelectionFromTop(first, trafficPosition.valid ? trafficPosition.offset : 0);
    target.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
      public boolean onPreDraw() {
        if (target.getViewTreeObserver().isAlive()) target.getViewTreeObserver().removeOnPreDrawListener(this);
        if (list == target) restoringScroll = false;
        return true;
      }
    });
  }

  void resetTrafficPosition() { trafficPosition.reset(); resetScroll = true; }

  void rememberFilters() {
    SharedPreferences.Editor e = prefs.edit();
    boolean remember = prefs.getBoolean("rememberFilters", true);
    e.putString("trafficQuery", remember ? filter : "")
        .putString("trafficProtocol", remember ? protocol : "All")
        .putString("trafficApp", remember ? selectedApp : "")
        .putString("trafficAppLabel", remember ? selectedAppLabel : "All apps").apply();
  }

  void resetFilters() {
    selectedApp = ""; selectedAppLabel = "All apps"; protocol = "All"; filter = "";
    resetTrafficPosition(); rememberFilters(); hideKeyboard(); render();
  }

  void render() {
    rememberTrafficPosition();
    wide = getResources().getConfiguration().orientation
        == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    status = substatus = count = filterSummary = certStatus = certSummary = null;
    start = appFilterButton = clearButton = heldForwardButton = null;
    interceptButton = forwardAllButton = filterButton = null;
    interceptStatus = heldStatus = emptyTitle = emptyMessage = null;
    resetFilters = null;
    filterPanel = null;
    search = null; list = null; adapter = null; restoringScroll = false;
    trafficScrolling = pendingTrafficRefresh = false;
    shell = col();
    shell.setBackgroundColor(BG);
    shell.setPadding(dp(12), dp(4), dp(12), dp(4));
    setContentView(shell);
    LinearLayout head = row();
    TextView title = text(detail != null ? "Exchange" : tab == 1 ? "Certificate" : tab == 2 ? "Settings" : "MITMy", 21, FG, true);
    title.setSingleLine(); title.setEllipsize(TextUtils.TruncateAt.END);
    head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
    if (detail == null && tab == 0) {
      interceptButton = iconButton("intercept", "Intercept off", this::toggleIntercept);
      forwardAllButton = iconButton("forward", "Forward all held requests", () -> interceptAction("/forward-all", new JSONObject()));
      head.addView(interceptButton, lp(48, 48));
      head.addView(forwardAllButton, lp(48, 48));
    }
    head.addView(iconButton(detail != null ? "back" : "settings", detail != null ? "Back to traffic" : "Settings", () -> {
      if (detail != null) { detail = null; tab = 0; }
      else tab = tab == 2 ? 0 : 2;
      hideKeyboard(); render();
    }), lp(48, 48));
    shell.addView(head, lp(-1, 48));
    page = col();
    shell.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
    if (detail != null) detailPage();
    else if (tab == 0) trafficPage();
    else if (tab == 1) certificatePage();
    else settingsPage();
    gap(shell, 4);
    nav = row(); nav.setBackground(bg(CARD, 18));
    String[] labels = {"Traffic", "Certificate", "Settings"};
    String[] icons = {"traffic", "cert", "settings"};
    for (int i = 0; i < 3; i++) {
      final int n = i;
      IconView item = iconButton(icons[i], labels[i], () -> {
        hideKeyboard(); detail = null; tab = n; render();
      });
      item.color = tab == i ? ACCENT : MUTED;
      item.setSelected(tab == i);
      if (Build.VERSION.SDK_INT >= 30) item.setStateDescription(tab == i ? "Selected" : "Not selected");
      ripple(item, tab == i ? SOFT : CARD, 18);
      nav.addView(item, new LinearLayout.LayoutParams(0, dp(48), 1));
    }
    shell.addView(nav, lp(-1, 48));
    updateStatus();
  }

  void trafficPage() {
    LinearLayout controls = page;
    if (wide) {
      page.setOrientation(LinearLayout.HORIZONTAL);
      controls = col();
      ScrollView scroll = new ScrollView(this); scroll.addView(controls);
      LinearLayout.LayoutParams cp = lp(236, -1); cp.rightMargin = dp(12);
      page.addView(scroll, cp);
    }
    LinearLayout box = row(); box.setBackground(bg(CARD, 16)); pad(box, 12, 8);
    LinearLayout label = col();
    status = text("Ready to capture", 14, FG, true);
    status.setSingleLine(); status.setEllipsize(TextUtils.TruncateAt.END);
    substatus = text("", 11, MUTED, false);
    substatus.setSingleLine(); substatus.setEllipsize(TextUtils.TruncateAt.END);
    label.addView(status); gap(label, 4); label.addView(substatus);
    box.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
    start = button("Start", true, this::toggleCapture);
    LinearLayout.LayoutParams bp = lp(72, 48); bp.leftMargin = dp(8);
    box.addView(start, bp); box.setMinimumHeight(dp(64));
    controls.addView(box, lp(-1, -2)); gap(controls, 8);

    LinearLayout searchRow = row();
    search = new EditText(this);
    search.setSingleLine(); search.setTextSize(13); search.setTypeface(regular);
    search.setTextColor(FG); search.setHintTextColor(MUTED);
    search.setHint("Search traffic"); search.setContentDescription("Search app, host, IP, path or status");
    search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
    search.setOnEditorActionListener((v, action, event) -> { hideKeyboard(); search.clearFocus(); return true; });
    pad(search, 12, 8); search.setBackground(bg(CARD, 14)); search.setText(filter);
    search.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
      public void onTextChanged(CharSequence s, int a, int b, int c) {
        filter = s.toString(); resetTrafficPosition(); applyFilter(); rememberFilters();
      }
      public void afterTextChanged(Editable e) {}
    });
    searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
    filterButton = iconButton("filter", "Expand filters", this::toggleFilters);
    searchRow.addView(filterButton, lp(48, 48));
    searchRow.addView(iconButton("export", "Export traffic", this::chooseTrafficExport), lp(48, 48));
    controls.addView(searchRow);

    filterPanel = col();
    LinearLayout choices = row();
    appFilterButton = button(selectedAppLabel, false, this::chooseAppFilter);
    appFilterButton.setSingleLine(); appFilterButton.setEllipsize(TextUtils.TruncateAt.END);
    appFilterButton.setContentDescription("Filter by app: " + selectedAppLabel);
    choices.addView(appFilterButton, new LinearLayout.LayoutParams(0, dp(48), 1));
    Button protocols = button(protocol, false, () -> {
      String[] names = {"All", "Held", "HTTP/1", "HTTP/2", "HTTP/3", "UDP", "Errors"};
      themedChoices("Protocol or status", names, Arrays.asList(names).indexOf(protocol), i -> {
        protocol = names[i]; resetTrafficPosition(); rememberFilters(); hideKeyboard(); render();
      });
    });
    protocols.setSingleLine(); protocols.setEllipsize(TextUtils.TruncateAt.END);
    protocols.setContentDescription("Protocol or status: " + protocol);
    LinearLayout.LayoutParams pp = lp(88, 48); pp.leftMargin = dp(8); choices.addView(protocols, pp);
    choices.addView(iconButton("reset", "Reset all filters", this::resetFilters), lp(48, 48));
    gap(filterPanel, 8); filterPanel.addView(choices); controls.addView(filterPanel);
    LinearLayout summaryRow = row();
    LinearLayout summary = col();
    count = text("", 11, MUTED, false); count.setSingleLine();
    count.setEllipsize(TextUtils.TruncateAt.END);
    filterSummary = text("", 11, ACCENT, false);
    filterSummary.setSingleLine(); filterSummary.setEllipsize(TextUtils.TruncateAt.END);
    summary.addView(count); gap(summary, 2); summary.addView(filterSummary);
    summaryRow.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
    clearButton = button("Clear all", false, this::confirmClearFlows);
    clearButton.setSingleLine();
    clearButton.setTextColor(RED);
    clearButton.setContentDescription("Clear all saved requests");
    clearButton.setTooltipText("Clear all saved requests");
    pad(clearButton, 8, 6);
    ripple(clearButton, BG, 12);
    LinearLayout.LayoutParams clearParams = lp(-2, 48); clearParams.leftMargin = dp(8);
    summaryRow.addView(clearButton, clearParams);
    summaryRow.addView(iconButton("newest", "Jump to newest request", () -> {
      hideKeyboard(); resetTrafficPosition(); applyFilter();
    }), lp(48, 48));
    summaryRow.setMinimumHeight(dp(48));
    controls.addView(summaryRow, lp(-1, -2));
    updateFilterBar();

    FrameLayout frame = new FrameLayout(this);
    list = new ListView(this); list.setDivider(null); list.setDividerHeight(0);
    list.setClipToPadding(false); list.setPadding(0, 0, 0, dp(4));
    list.setContentDescription("Requests");
    adapter = new FlowAdapter(); list.setAdapter(adapter);
    list.setOnScrollListener(new AbsListView.OnScrollListener() {
      public void onScroll(AbsListView v, int first, int visible, int total) {}
      public void onScrollStateChanged(AbsListView v, int state) {
        trafficScrolling = state != SCROLL_STATE_IDLE;
        if (!trafficScrolling && pendingTrafficRefresh) {
          pendingTrafficRefresh = false; applyFilter();
        }
      }
    });
    frame.addView(list, new FrameLayout.LayoutParams(-1, -1));
    LinearLayout empty = col(); empty.setGravity(Gravity.CENTER); pad(empty, 16, 12);
    emptyTitle = text("Your traffic, in focus", 17, FG, true); empty.addView(emptyTitle);
    gap(empty, 8); emptyMessage = text("", 12, MUTED, false);
    emptyMessage.setGravity(Gravity.CENTER); empty.addView(emptyMessage);
    resetFilters = button("Reset filters", false, this::resetFilters);
    gap(empty, 8); empty.addView(resetFilters, lp(-1, 48));
    frame.addView(empty, new FrameLayout.LayoutParams(-1, -1)); list.setEmptyView(empty);
    list.setOnItemClickListener((a, v, pos, id) -> openFlow(filtered.get(pos)));
    page.addView(frame, wide ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
    applyFilter();
  }

  void toggleFilters() {
    rememberTrafficPosition();
    filtersExpanded = !filtersExpanded;
    prefs.edit().putBoolean("filtersExpanded", filtersExpanded).apply();
    hideKeyboard(); updateFilterBar(); restoreTrafficPosition();
  }

  void updateFilterBar() {
    if (filterPanel == null) return;
    filterPanel.setVisibility(filtersExpanded ? View.VISIBLE : View.GONE);
    boolean active = !selectedApp.isEmpty() || !protocol.equals("All") || !filter.isEmpty();
    filterButton.color = active || filtersExpanded ? ACCENT : MUTED;
    filterButton.setSelected(filtersExpanded); filterButton.invalidate();
    filterButton.setContentDescription((filtersExpanded ? "Collapse" : "Expand") + " filters" + (active ? ", filters active" : ""));
    filterButton.setTooltipText(filterButton.getContentDescription());
    if (Build.VERSION.SDK_INT >= 30) filterButton.setStateDescription(filtersExpanded ? "Expanded" : "Collapsed");
    if (filterSummary != null) filterSummary.setText(selectedAppLabel + " · " + protocol + (filter.isEmpty() ? "" : " · Search active"));
    updateTrafficCount();
  }

  void updateTrafficCount() {
    if (count != null) count.setText(filtered.size() + " shown / " + (flows.size() + heldFlows.size())
        + " total" + (heldFlows.isEmpty() ? "" : " · " + heldFlows.size() + " held"));
  }

  void updateStatus() {
    updateInterceptControls();
    if (status == null) return;
    String s =
        CaptureService.busy
            ? CaptureService.state + "…"
            : CaptureService.running
                ? CaptureService.state
                : CaptureService.error.isEmpty() ? "Ready to capture" : "Needs attention";
    status.setText(s);
    status.setTextColor(CaptureService.running ? GREEN : FG);
    String mode = prefs.getString("mode", "vpn");
    String desc =
        CaptureService.error.isEmpty()
            ? (mode.equals("vpn")
                ? (wide ? "VPN · H1 / H2" : "VPN · HTTP/1 + HTTP/2") + (prefs.getBoolean("http3", true) ? (wide ? " / H3" : " + HTTP/3") : "")
                : "Proxy · 127.0.0.1:" + prefs.getInt("proxyPort", 8088))
            : "Tap status to view the error";
    substatus.setText(desc);
    substatus.setTextColor(CaptureService.error.isEmpty() ? MUTED : RED);
    status.setOnClickListener(
        v -> {
          if (!CaptureService.error.isEmpty()) notice("Capture error", CaptureService.error);
        });
    substatus.setOnClickListener(v -> status.performClick());
    start.setText(CaptureService.busy ? "Wait" : CaptureService.running ? "Stop" : "Start");
    start.setEnabled(!CaptureService.busy && caReady);
    updateTrafficCount();
  }

  void toggleCapture() {
    if (CaptureService.running) {
      startService(new Intent(this, CaptureService.class).setAction("STOP"));
      updateStatus();
      return;
    }
    if (prefs.getString("mode", "vpn").equals("vpn")) {
      Intent p = VpnService.prepare(this);
      if (p != null) {
        startActivityForResult(p, VPN);
        return;
      }
    }
    begin();
  }

  void begin() {
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
            != PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 44);
    startForegroundService(new Intent(this, CaptureService.class));
    ui.postDelayed(this::updateStatus, 100);
  }

  void hideKeyboard() {
    View f = getCurrentFocus();
    if (f != null)
      ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
          .hideSoftInputFromWindow(f.getWindowToken(), 0);
  }

  void loadFlows() {
    if (loading) return;
    loading = true;
    io.execute(
        () -> {
          ArrayList<JSONObject> got = new ArrayList<>();
          try {
            JSONObject queue = null;
            if (CaptureService.running) {
              String data = engineRequest("/flows", null);
              if (!data.trim().equals("null")) {
                JSONArray a = new JSONArray(data);
                for (int i = a.length() - 1; i >= 0; i--) got.add(flowSummary(a.getJSONObject(i)));
              }
              queue = new JSONObject(engineRequest("/intercept", null));
            } else {
              File[] files =
                  new File(CaptureService.dir(this), "flows")
                      .listFiles((d, n) -> n.endsWith(".json"));
              if (files != null) {
                Arrays.sort(files, Comparator.comparing(File::getName).reversed());
                for (File f : files) {
                  JSONObject o = new JSONObject(CaptureService.read(f));
                  got.add(flowSummary(o));
                }
              }
            }
            final JSONObject snapshot = queue;
            runOnUiThread(
                () -> {
                  flows = got;
                  if (snapshot != null && CaptureService.running) applyInterceptSnapshot(snapshot);
                  else { heldFlows.clear(); interceptKnown = false; }
                  applyFilter();
                  updateStatus();
                });
          } catch (Exception ignored) {
            runOnUiThread(() -> { interceptKnown = false; updateInterceptControls(); });
          } finally {
            loading = false;
          }
        });
  }

  String engineRequest(String path, JSONObject payload) throws Exception {
    JSONObject ready = new JSONObject(CaptureService.read(new File(CaptureService.dir(this), "ready.json")));
    JSONObject cfg = new JSONObject(CaptureService.read(new File(CaptureService.dir(this), "config.json")));
    HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + ready.getInt("port") + path).openConnection();
    c.setConnectTimeout(2000); c.setReadTimeout(3000);
    c.setRequestProperty("Authorization", "Bearer " + cfg.getString("token"));
    try {
      if (payload != null) {
        c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
      }
      int code = c.getResponseCode();
      if (code != 200) {
        if (code == 404 && path.equals("/forward"))
          throw new IOException("This request was already forwarded or canceled by its client.");
        try (InputStream err = c.getErrorStream()) {
          throw new IOException(err == null ? "Capture engine returned HTTP " + code : new String(readAll(err), StandardCharsets.UTF_8).trim());
        }
      }
      try (InputStream in = c.getInputStream()) { return new String(readAll(in), StandardCharsets.UTF_8); }
    } finally { c.disconnect(); }
  }

  void applyInterceptSnapshot(JSONObject snapshot) {
    interceptEnabled = snapshot.optBoolean("enabled");
    interceptKnown = true;
    prefs.edit().putBoolean("intercept", interceptEnabled).apply();
    heldFlows.clear();
    JSONArray pending = snapshot.optJSONArray("pending");
    if (pending != null) for (int i = 0; i < pending.length(); i++) {
      JSONObject f = pending.optJSONObject(i);
      if (f != null) heldFlows.add(f);
    }
  }

  boolean isHeld(String id) {
    for (JSONObject f : heldFlows) if (f.optString("id").equals(id)) return true;
    return false;
  }

  void updateInterceptControls() {
    boolean running = CaptureService.running;
    boolean ready = !interceptBusy && !CaptureService.busy && (!running || interceptKnown);
    if (!running) { interceptKnown = false; interceptEnabled = prefs.getBoolean("intercept", false); }
    if (interceptButton != null) {
      interceptButton.color = interceptEnabled ? GREEN : MUTED;
      interceptButton.setSelected(interceptEnabled);
      ripple(interceptButton, Color.TRANSPARENT, 14);
      interceptButton.invalidate();
      if (Build.VERSION.SDK_INT >= 30) interceptButton.setStateDescription(interceptBusy ? "Updating" : interceptEnabled ? "On" : "Off");
      interceptButton.setEnabled(ready);
      interceptButton.setAlpha(ready ? 1f : .5f);
      interceptButton.setContentDescription(interceptEnabled ? "Intercept on. Turn off and forward held requests" : "Intercept off. Turn on to hold requests");
      forwardAllButton.setEnabled(ready && running && !heldFlows.isEmpty());
      forwardAllButton.setAlpha(forwardAllButton.isEnabled() ? 1f : .5f);
      forwardAllButton.setContentDescription("Forward all " + heldFlows.size() + " held requests, including hidden requests");
      interceptButton.setTooltipText(interceptButton.getContentDescription());
      forwardAllButton.setTooltipText(forwardAllButton.getContentDescription());
      if (interceptStatus != null) interceptStatus.setText(!running ? (interceptEnabled ? "Requests will be held when capture starts" : "Turn intercept on to hold HTTP requests")
          : !interceptKnown ? "Refreshing intercept queue..."
          : interceptEnabled ? heldFlows.size() + " held requests \u00b7 waiting for Forward" : "Requests pass through immediately");
    }
    if (heldForwardButton != null && detail != null) {
      boolean waiting = running && isHeld(detail.optString("id"));
      heldForwardButton.setEnabled(ready && waiting);
      heldForwardButton.setAlpha(heldForwardButton.isEnabled() ? 1f : .5f);
      heldForwardButton.setText(interceptBusy ? "Updating..." : "Forward");
      heldStatus.setText(!running ? "Capture stopped. This request is no longer held."
          : !interceptKnown ? "Refreshing request status..."
          : waiting ? "Held before sending to the server."
          : "No longer held. Check Traffic for the completed exchange or client error.");
    }
  }

  void toggleIntercept() {
    if (interceptBusy || CaptureService.busy) return;
    if (!CaptureService.running) {
      interceptEnabled = !interceptEnabled;
      prefs.edit().putBoolean("intercept", interceptEnabled).apply();
      updateInterceptControls(); return;
    }
    try { interceptAction("/intercept", new JSONObject().put("enabled", !interceptEnabled)); }
    catch (JSONException ignored) {}
  }

  void editHeld(JSONObject f) {
    if (!CaptureService.running || !isHeld(f.optString("id"))) { notice("No longer held", "This request was forwarded or canceled by its client."); return; }
    replayEditor = new ReplayEditor(this); replayEditor.openHeld(f);
  }

  void forwardHeld(JSONObject f) {
    try { interceptAction("/forward", new JSONObject().put("id", f.getString("id"))); }
    catch (JSONException ignored) {}
  }

  void interceptAction(String path, JSONObject payload) {
    if (interceptBusy || !CaptureService.running) return;
    interceptBusy = true; updateInterceptControls();
    if (adapter != null) adapter.notifyDataSetChanged();
    io.execute(() -> {
      try {
        JSONObject snapshot = new JSONObject(engineRequest(path, payload));
        runOnUiThread(() -> {
          applyInterceptSnapshot(snapshot);
          interceptBusy = false;
          applyFilter(); updateInterceptControls(); loadFlows();
          if (path.equals("/forward-all")) Toast.makeText(this,
              "Forwarded " + snapshot.optInt("forwarded") + " requests", Toast.LENGTH_SHORT).show();
        });
      } catch (Exception e) {
        runOnUiThread(() -> {
          interceptBusy = false; updateInterceptControls(); applyFilter(); loadFlows();
          notice("Intercept action failed", e.getMessage());
        });
      }
    });
  }

  // Match the engine's lightweight list records without discarding body sizes.
  // This only changes the in-memory object; details still load the full saved file.
  static JSONObject flowSummary(JSONObject flow) throws JSONException {
    for (String key : new String[] {"request", "response"}) {
      JSONObject body = flow.optJSONObject(key);
      if (body != null) {
        JSONObject summary = new JSONObject();
        if (body.has("bytes")) summary.put("bytes", body.get("bytes"));
        if (body.has("truncated")) summary.put("truncated", body.get("truncated"));
        flow.put(key, summary);
      }
    }
    JSONObject packet = flow.optJSONObject("packet");
    if (packet != null) { packet.remove("decoded"); packet.remove("responseDecoded"); }
    return flow;
  }

  static String packetSummary(JSONObject flow) {
    JSONObject packet = flow.optJSONObject("packet");
    JSONObject body = flow.optJSONObject("request");
    long bytes = body == null ? -1 : body.optLong("bytes", -1);
    JSONObject reply = flow.optJSONObject("response");
    String size = bytes < 0 ? "size unavailable" : bytes + " bytes";
    if (packet != null && packet.optString("direction").equals("Exchange") && reply != null)
      size = bytes + " \u2192 " + reply.optLong("bytes") + " bytes \u00b7 " + flow.optLong("duration") + " ms";
    return (packet == null ? "UDP" : packet.optString("direction", "UDP"))
        + " \u00b7 port " + flow.optInt("destinationPort") + " \u00b7 " + size;
  }

  void applyFilter() {
    // Finish a drag/fling before applying live updates, so polling cannot interrupt it.
    if (trafficScrolling && !resetScroll) { pendingTrafficRefresh = true; return; }
    rememberTrafficPosition();
    filtered.clear();
    String q = filter.toLowerCase(Locale.ROOT);
    ArrayList<JSONObject> visible = new ArrayList<>(heldFlows);
    visible.addAll(flows);
    for (JSONObject f : visible) {
      String p = f.optString("protocol");
      if (p.equals("Replay")) p = f.optString("upstream");
      boolean pm =
          protocol.equals("All")
              || (protocol.equals("Held") && f.optBoolean("pending"))
              || (protocol.equals("Errors") && (!f.optString("error").isEmpty() || f.optInt("status") >= 400))
              || p.startsWith(protocol);
      if (pm && (selectedApp.isEmpty() || selectedApp.equals(appKey(f)))
          && (f.optString("url") + " " + f.optString("method") + " " + f.optInt("status")
              + " " + appLabel(f) + " " + f.optString("appPackage") + " " + f.optString("hostname") + " " + f.optString("destinationIp"))
              .toLowerCase(Locale.ROOT)
              .contains(q)) filtered.add(f);
    }
    if (adapter != null) adapter.notifyDataSetChanged();
    resetScroll = false;
    restoreTrafficPosition(); updateFilterBar();
    if (clearButton != null) {
      clearButton.setEnabled(!flows.isEmpty());
      clearButton.setAlpha(flows.isEmpty() ? .4f : 1f);
    }
    if (emptyTitle != null) {
      boolean narrowed = !filter.isEmpty() || !selectedApp.isEmpty() || !protocol.equals("All");
      emptyTitle.setText(narrowed ? "No matching requests" : "Your traffic, in focus");
      emptyMessage.setText(narrowed ? "Try another app or reset your filters."
          : "Export and trust the CA, then start capture.\nOpen another app to inspect its requests.");
      resetFilters.setVisibility(narrowed ? View.VISIBLE : View.GONE);
    }
  }

  static String appKey(JSONObject f) {
    String pkg = f.optString("appPackage");
    return !pkg.isEmpty() ? "pkg:" + pkg : "uid:" + f.optInt("appUid", -1);
  }

  static String appFilterLabel(JSONObject f) {
    String[] names = appLabel(f).split(" / ");
    return names[0] + (names.length > 1 ? " + " + (names.length - 1) + " shared apps" : "");
  }

  void chooseAppFilter() { chooseApp(false); }

  void chooseApp(boolean exporting) {
    hideKeyboard();
    ArrayList<JSONObject> sorted = new ArrayList<>(flows);
    if (!exporting) sorted.addAll(heldFlows);
    sorted.sort(Comparator.comparing(MainActivity::appLabel, String.CASE_INSENSITIVE_ORDER));
    LinkedHashMap<String, String> names = new LinkedHashMap<>();
    HashMap<String, Integer> counts = new HashMap<>();
    for (JSONObject f : sorted) {
      String key = appKey(f), pkg = f.optString("appPackage");
      names.put(key, appFilterLabel(f) + "\n" + (pkg.isEmpty() ? key : pkg));
      counts.put(key, counts.getOrDefault(key, 0) + 1);
    }
    if (!exporting && !selectedApp.isEmpty() && !names.containsKey(selectedApp)) {
      names.put(selectedApp, selectedAppLabel); counts.put(selectedApp, 0);
    }
    ArrayList<String> keys = new ArrayList<>(), labels = new ArrayList<>();
    if (!exporting) { keys.add(""); labels.add("All apps · " + sorted.size()); }
    for (Map.Entry<String, String> entry : names.entrySet()) {
      keys.add(entry.getKey());
      labels.add(entry.getValue().replace("\n", " · " + counts.get(entry.getKey()) + "\n"));
    }
    LinearLayout content = col();
    EditText query = input(""); query.setSingleLine(); query.setHint("Find an app or package");
    query.setHintTextColor(MUTED); query.setBackground(bg(BG, 14)); query.setGravity(Gravity.CENTER_VERTICAL); pad(query, 12, 8);
    query.setContentDescription("Find an app or package"); content.addView(query, lp(-1, 48)); gap(content, 10);
    ArrayList<String> visibleKeys = new ArrayList<>(keys), visibleLabels = new ArrayList<>(labels);
    BaseAdapter choices = new BaseAdapter() {
      public int getCount() { return visibleKeys.size(); }
      public Object getItem(int p) { return visibleKeys.get(p); }
      public long getItemId(int p) { return p; }
      public View getView(int p, View recycled, ViewGroup parent) {
        return choiceRow(visibleLabels.get(p), !exporting && visibleKeys.get(p).equals(selectedApp));
      }
    };
    TextView empty = text(exporting && keys.isEmpty() ? "No saved requests to export" : "No matching apps", 13, MUTED, false);
    empty.setGravity(Gravity.CENTER); pad(empty, 8, 12);
    ListView apps = new ListView(this); apps.setAdapter(choices); apps.setDivider(null); apps.setDividerHeight(dp(6));
    FrameLayout area = new FrameLayout(this); area.addView(apps, new FrameLayout.LayoutParams(-1,-1));
    area.addView(empty, new FrameLayout.LayoutParams(-1,-1)); apps.setEmptyView(empty);
    content.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));
    ThemeDialog dialog = new ThemeDialog(this, exporting ? "Export one app" : "Filter by app", 580);
    dialog.body(content); dialog.action("Cancel", false, dialog::dismiss);
    apps.setOnItemClickListener((a, v, position, id) -> {
      String key = visibleKeys.get(position);
      String label = key.isEmpty() ? "All apps" : names.get(key).split("\n", 2)[0];
      dialog.dismiss(); hideKeyboard();
      if (exporting) {
        ArrayList<JSONObject> appFlows = new ArrayList<>();
        for (JSONObject f : flows) if (appKey(f).equals(key)) appFlows.add(f);
        chooseExportFormat(appFlows, label);
      } else {
        selectedApp = key; selectedAppLabel = label;
        resetTrafficPosition(); rememberFilters(); render();
      }
    });
    query.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
      public void afterTextChanged(Editable e) {}
      public void onTextChanged(CharSequence s, int a, int b, int c) {
        visibleKeys.clear(); visibleLabels.clear();
        String q = s.toString().toLowerCase(Locale.ROOT);
        for (int i = 0; i < keys.size(); i++) if (labels.get(i).toLowerCase(Locale.ROOT).contains(q)) {
          visibleKeys.add(keys.get(i)); visibleLabels.add(labels.get(i));
        }
        choices.notifyDataSetChanged();
      }
    });
    dialog.show();
    dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
  }

  void confirmClearFlows() {
    new AlertDialog.Builder(this).setTitle("Clear saved requests?")
        .setMessage("Delete all saved requests and responses, including those hidden by filters. New traffic will still appear while capture is running.")
        .setNegativeButton("Cancel", null).setPositiveButton("Clear", (d, w) -> clearFlows()).show();
  }

  static String appLabel(JSONObject f) {
    String name = f.optString("appName");
    if (!name.isEmpty()) return name;
    int uid = f.optInt("appUid", -1);
    return uid >= 0 ? "UID " + uid : "Unknown app";
  }

  static String connectionDetails(JSONObject f) {
    return "App: " + appLabel(f) + "\nPackage: " + f.optString("appPackage", "Unavailable")
        + "\nUID: " + f.optInt("appUid", -1) + " · " + f.optString("attribution", "Not recorded")
        + "\nHostname: " + f.optString("hostname", "Unavailable") + " (" + f.optString("hostnameSource", "Not recorded") + ")"
        + "\nDestination: " + f.optString("destinationIp", "Unavailable") + ":" + f.optInt("destinationPort")
        + "\nSource: " + f.optString("sourceIp", "Unavailable") + ":" + f.optInt("sourcePort");
  }

  class FlowAdapter extends BaseAdapter {
    public int getCount() {
      return filtered.size();
    }

    public Object getItem(int p) {
      return filtered.get(p);
    }

    public long getItemId(int p) {
      return p;
    }

    public View getView(int pos, View recycled, android.view.ViewGroup parent) {
      JSONObject f = filtered.get(pos);
      LinearLayout outer = col();
      boolean compact = prefs.getBoolean("compactRows", true);
      outer.setPadding(0, 0, 0, dp(compact ? 6 : 8));
      LinearLayout box = col();
      pad(box, 12, compact ? 8 : 12);
      ripple(box, CARD, 17);
      LinearLayout r = row();
      TextView method = text(f.optString("method", "GET"), 11, ACCENT, true);
      method.setMinimumHeight(dp(24)); method.setGravity(Gravity.CENTER);
      method.setSingleLine(); method.setEllipsize(TextUtils.TruncateAt.END); method.setIncludeFontPadding(false);
      method.setTextColor(methodColor(f.optString("method")));
      method.setBackground(bg(tint(methodColor(f.optString("method"))), 7));
      LinearLayout.LayoutParams methodParams = lp(64, 24); methodParams.rightMargin = dp(8); r.addView(method, methodParams);
      TextView protocolLabel = text(f.optString("protocol"), 11, protocolColor(f.optString("protocol")), true);
      protocolLabel.setGravity(Gravity.CENTER_VERTICAL);
      r.addView(protocolLabel, new LinearLayout.LayoutParams(0, -2, 1));
      boolean packet = f.optJSONObject("packet") != null;
      boolean held = f.optBoolean("pending");
      boolean err = !f.optString("error").isEmpty();
      boolean httpError = f.optInt("status") >= 400;
      TextView st =
          text(held ? "HELD" : err ? "FAILED" : packet ? f.optJSONObject("packet").optString("decodedProtocol") : String.valueOf(f.optInt("status")), 11, held ? ACCENT : err || httpError ? RED : GREEN, true);
      r.addView(st);
      box.addView(r);
      String u = f.optString("url");
      Uri uri = Uri.parse(u);
      String hostname = f.optString("hostname");
      TextView host = text(!hostname.isEmpty() ? hostname : uri.getHost() == null ? u : uri.getHost(), 15, FG, true);
      host.setSingleLine();
      host.setEllipsize(TextUtils.TruncateAt.END);
      gap(box, 4);
      box.addView(host);
      String path = uri.getEncodedPath();
      if (path == null || path.isEmpty()) path = "/";
      if (uri.getEncodedQuery() != null) path += "?" + uri.getEncodedQuery();
      if (packet) path = packetSummary(f);
      TextView pathView = text(path, 11, MUTED, false);
      pathView.setSingleLine();
      pathView.setEllipsize(TextUtils.TruncateAt.END);
      gap(box, 3);
      box.addView(pathView);
      LinearLayout metadata = row();
      TextView app = text(appLabel(f), 11, ACCENT, true);
      app.setSingleLine(); app.setEllipsize(TextUtils.TruncateAt.END);
      gap(box, 4);
      metadata.addView(app, new LinearLayout.LayoutParams(0, -2, 1));
      if (compact) metadata.addView(text(held ? "Waiting" : packet ? "UDP" : f.optLong("duration") + " ms", 11, MUTED, false));
      box.addView(metadata);
      String ip = f.optString("destinationIp");
      if (prefs.getBoolean("showDestination", false) && !ip.isEmpty()) {
        TextView address = text(ip + "  ·  " + f.optString("hostnameSource", "IP only"), 11, MUTED, false);
        address.setSingleLine(); address.setEllipsize(TextUtils.TruncateAt.END); box.addView(address);
      }
      if (!compact) {
      gap(box, 6);
      box.addView(
          text(
              (held ? "Waiting   \u00b7   " : packet ? "" : f.optLong("duration") + " ms   \u00b7   ")
                  + f.optString("time").replace('T', ' ').replace("Z", " UTC"),
              10,
              MUTED,
              false));
      }
      if (held) {
        gap(box, 8);
        Button forward = button("Forward", true, () -> forwardHeld(f));
        forward.setEnabled(CaptureService.running && interceptKnown && !interceptBusy);
        forward.setAlpha(forward.isEnabled() ? 1f : .5f);
        forward.setContentDescription("Forward " + f.optString("method") + " " + f.optString("url"));
        forward.setFocusable(false);
        LinearLayout actions = row();
        Button edit = button("Edit", false, () -> editHeld(f)); edit.setFocusable(false); edit.setEnabled(forward.isEnabled());
        actions.addView(edit, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams next = new LinearLayout.LayoutParams(0, dp(48), 1); next.leftMargin = dp(8);
        actions.addView(forward, next); box.addView(actions);
        box.setOnClickListener(v -> openFlow(f));
      }
      outer.addView(box, lp(-1, -2));
      return outer;
    }
  }

  void openFlow(JSONObject f) {
    hideKeyboard();
    if (f.optBoolean("pending")) { detail = f; render(); return; }
    io.execute(
        () -> {
          try {
            JSONObject full =
                new JSONObject(
                    CaptureService.read(
                        new File(
                            new File(CaptureService.dir(this), "flows"),
                            f.getString("id") + ".json")));
            runOnUiThread(
                () -> {
                  detail = full;
                  render();
                });
          } catch (Exception e) {
            runOnUiThread(
                () ->
                    notice(
                        "Exchange expired",
                        "The storage limit removed this exchange. Increase the retained exchange"
                            + " count in Settings."));
          }
        });
  }

  LinearLayout scrollPage() {
    ScrollView s = new ScrollView(this);
    s.setFillViewport(true);
    s.setClipToPadding(false);
    LinearLayout c = col();
    c.setPadding(0, 0, 0, dp(12));
    s.addView(c);
    page.addView(s, lp(-1, -1));
    return c;
  }

  LinearLayout card(LinearLayout parent, String title) {
    LinearLayout c = col();
    c.setBackground(bg(CARD, 20));
    pad(c, 18, 16);
    if (!title.isEmpty()) {
      c.addView(text(title, 15, FG, true));
      gap(c, 10);
    }
    parent.addView(c, lp(-1, -2));
    gap(parent, 12);
    return c;
  }

  void paragraph(LinearLayout p, String s) {
    TextView t = text(s, 12, MUTED, false);
    t.setLineSpacing(dp(3), 1);
    p.addView(t);
  }

  void action(LinearLayout p, String label, Runnable r) {
    gap(p, 10);
    p.addView(button(label, false, r), lp(-1, 48));
  }

  void certificateInfo() {
    io.execute(() -> {
      String result;
      try { result = CertificateStatus.read(this).details; }
      catch (Exception e) { result = "Unable to check certificate: " + e.getMessage(); }
      final String info = result;
      ui.post(() -> { if (!isDestroyed()) notice("Certificate identity", info); });
    });
  }

  void refreshCertificateStatus() {
    final TextView label = certStatus, summary = certSummary;
    if (label == null) return;
    label.setText("Checking trust…"); label.setTextColor(MUTED);
    io.execute(() -> {
      CertificateStatus checked = null; String error = null;
      try { checked = CertificateStatus.read(this); } catch (Exception e) { error = e.getMessage(); }
      final CertificateStatus state = checked; final String failure = error;
      ui.post(() -> {
        if (isDestroyed() || certStatus != label) return;
        label.setText(state == null ? "Unable to check" : state.title);
        label.setTextColor(state != null && state.system && state.valid ? GREEN : MUTED);
        summary.setText(state == null ? "Certificate status unavailable: " + failure : state.summary);
      });
    });
  }

  LinearLayout disclosure(LinearLayout parent, String title) {
    LinearLayout container = card(parent, ""); pad(container, 12, 6);
    LinearLayout content = col(); pad(content, 6, 10); content.setVisibility(View.GONE);
    Button toggle = button(title + "  +", false, () -> {});
    toggle.setOnClickListener(v -> {
      boolean show = content.getVisibility() != View.VISIBLE;
      content.setVisibility(show ? View.VISIBLE : View.GONE);
      toggle.setText(title + (show ? "  −" : "  +"));
      if (Build.VERSION.SDK_INT >= 30) toggle.setStateDescription(show ? "Expanded" : "Collapsed");
    });
    container.addView(toggle, lp(-1, 48)); container.addView(content, lp(-1, -2)); return content;
  }

  void pairedActions(LinearLayout parent, String first, Runnable one, String second, Runnable two) {
    LinearLayout row = row(); gap(parent, 10);
    row.addView(button(first, false, one), new LinearLayout.LayoutParams(0, dp(48), 1));
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(48), 1); p.leftMargin = dp(8);
    row.addView(button(second, false, two), p); parent.addView(row);
  }

  void newCertificate() {
    if (CaptureService.running || CaptureService.busy || !caReady) {
      notice("Stop capture first", "A new CA changes the certificate that clients must trust."); return;
    }
    LinearLayout form = col(); form.setPadding(dp(20),dp(8),dp(20),dp(8));
    String[] labels = {"Certificate name", "Organization", "Organizational unit", "Country (two letters, optional)", "State / province (optional)", "City / locality (optional)"};
    String[] keys = {"commonName","organization","unit","country","state","locality"};
    String[] defaults = {"MITMy Local Inspection Root CA","MITMy","On-device HTTPS Inspection","","",""};
    EditText[] fields = new EditText[6];
    for (int i=0;i<6;i++) {form.addView(text(labels[i],12,MUTED,false)); fields[i]=input(defaults[i]); form.addView(fields[i]); gap(form,8);}
    ScrollView sc = new ScrollView(this);sc.addView(form);
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("New CA identity").setView(sc)
        .setNegativeButton("Cancel",null).setPositiveButton("Continue",null).create();
    dialog.setOnShowListener(v -> dialog.getButton(-1).setOnClickListener(b -> {
      JSONObject profile = new JSONObject();
      try {
        for (int i=0;i<6;i++) {
          String value = fields[i].getText().toString().trim();
          if (i==3)value=value.toUpperCase(Locale.ROOT);
          if ((i<3 && value.isEmpty()) || value.length()>128 || value.indexOf('\n')>=0 || value.indexOf('\r')>=0 || value.indexOf(0)>=0 || (i==3 && !value.isEmpty() && !value.matches("[A-Z]{2}"))) {
            fields[i].setError(i==3?"Use a two-letter country code":"Enter a valid value (up to 128 characters)");return;
          }
          profile.put(keys[i],value);
        }
      } catch (Exception e) {notice("Invalid identity",e.getMessage());return;}
      new AlertDialog.Builder(this).setTitle("Replace the active CA?")
          .setMessage("Export and import the NEW CA into IQOOSu afterward. The old installed certificate will no longer match new captures. Location fields can stay blank.")
          .setNegativeButton("Cancel",null).setPositiveButton("Generate",(d,w) -> {
            dialog.dismiss(); caReady=false; render();
            io.execute(() -> {
              String failure=null;
              try {CaptureService.regenerateCA(this,profile);}catch(Exception e){failure=e.getMessage();}
              boolean usable=false;
              try {CaptureService.initCA(this);usable=true;}catch(Exception e){if(failure==null)failure=e.getMessage();}
              final String error=failure; final boolean ready=usable;
              ui.post(() -> {if(isDestroyed())return;caReady=ready;render();notice(error==null?"New CA generated":"Generation failed",error==null?"Export the new CA, import it in IQOOSu, and apply the trust overlays before capturing.":error);});
            });
          }).show();
    }));dialog.show();
  }

  void certificatePage() {
    LinearLayout c = scrollPage();
    LinearLayout intro = card(c, "Certificate trust");
    certStatus = text("Checking trust…", 18, MUTED, true); intro.addView(certStatus);
    certSummary = text("", 12, MUTED, false); gap(intro, 6); intro.addView(certSummary);
    pairedActions(intro, "Refresh", this::refreshCertificateStatus, "Identity", this::certificateInfo);
    pairedActions(intro, "Export DER", () -> exportCert("cer"), "Export PEM", () -> exportCert("pem"));
    refreshCertificateStatus();
    LinearLayout steps = disclosure(c, "System installation");
    paragraph(steps, "1. Export the current certificate.\n2. Import it in IQOOSu → Certificates.\n3. Apply the system / Conscrypt overlay.\n4. Restart MITMy and the apps you inspect.\n\nThe private key stays inside MITMy.");
    action(steps, "Open IQOOSu", () -> {
          Intent i = getPackageManager().getLaunchIntentForPackage("dev.iqoosu.manager");
          if (i == null) {
            for (ApplicationInfo a : getPackageManager().getInstalledApplications(0)) {
              if (getPackageManager()
                  .getApplicationLabel(a)
                  .toString()
                  .equalsIgnoreCase("IQOOSu")) {
                i = getPackageManager().getLaunchIntentForPackage(a.packageName);
                break;
              }
            }
          }
          if (i != null) startActivity(i);
          else notice("IQOOSu", "Open IQOOSu from your launcher and import the exported CA.");
    });
    LinearLayout compatibility = disclosure(c, "Android 17 compatibility");
    paragraph(compatibility, "For apps requiring Certificate Transparency. Enable MITMy in Vector and select the apps to inspect, then restart those apps. Only this CA is exempt, during capture.");
    paragraph(compatibility, "Using Hide My Applist? In each inspected app's rules, add MITMy to the visible-app exceptions and save. For Play Store, do this for Google Play Store and Google Play services. Restart Play Store afterward.");
    android.widget.Switch ct = new android.widget.Switch(this);
    ct.setText("Scoped CT compatibility"); ct.setTextColor(FG); ct.setTextSize(13); ct.setTypeface(regular); ct.setMinHeight(dp(48));
    ct.setChecked(prefs.getBoolean("ctCompatibility", false));
    ct.setOnCheckedChangeListener((button, enabled) -> {
      prefs.edit().putBoolean("ctCompatibility", enabled).apply();
      CtPolicyProvider.publishProps(this);
    });
    compatibility.addView(ct);
    LinearLayout pinning = disclosure(c, "App-level pinning bypass");
    paragraph(pinning, "For apps that reject this CA even when trusted (custom TrustManager, OkHttp CertificatePinner). Enable MITMy in Vector and select the apps to inspect, then restart those apps. Only active during capture.");
    android.widget.Switch pin = new android.widget.Switch(this);
    pin.setText("Scoped pinning bypass"); pin.setTextColor(FG); pin.setTextSize(13); pin.setTypeface(regular); pin.setMinHeight(dp(48));
    pin.setChecked(prefs.getBoolean("pinBypass", false));
    pin.setOnCheckedChangeListener((button, enabled) -> {
      prefs.edit().putBoolean("pinBypass", enabled).apply();
      CtPolicyProvider.publishProps(this);
    });
    pinning.addView(pin);
    LinearLayout advanced = disclosure(c, "Advanced & limits");
    paragraph(advanced, "HTTP/1.0, HTTP/1.1 and HTTP/2 over TCP; HTTP/3 over QUIC in VPN mode. Private trust stores, ECH, client-certificate TLS and pinning libraries other than OkHttp/platform TrustManager can still prevent inspection. A system CA match does not override those app policies.");
    action(advanced, "Generate a new CA", this::newCertificate);
  }

  void detailPage() {
    final JSONObject f = detail;
    if (f.optBoolean("pending")) { heldDetailPage(f); return; }
    if (f.has("packet")) { udpDetailPage(f); return; }
    LinearLayout c = scrollPage();
    LinearLayout summary = card(c, f.optString("method") + "  ·  " + f.optString("protocol"));
    TextView url = text(f.optString("url"), 14, FG, true);
    url.setTextIsSelectable(true);
    summary.addView(url);
    gap(summary, 8);
    paragraph(summary, connectionDetails(f));
    action(summary, "Filter this app", () -> {
      selectedApp = appKey(f);
      selectedAppLabel = appFilterLabel(f);
      filter = ""; protocol = "All";
      detail = null; tab = 0; render(); applyFilter();
    });
    gap(summary, 8);
    paragraph(
        summary,
        (f.optInt("status") == 0 ? "No response" : "Status " + f.optInt("status"))
            + "   ·   "
            + f.optLong("duration")
            + " ms\nUpstream: "
            + f.optString("upstream", "—")
            + "\n"
            + f.optString("tls"));
    if (!f.optString("error").isEmpty()) {
      gap(summary, 8);
      summary.addView(text(f.optString("error"), 12, RED, false));
      if (f.optString("error").contains("unknown certificate")) paragraph(summary,
          "The client rejected MITMy's certificate. Check the matching CA in its trust store. On Android 17, check scoped CT compatibility and make MITMy visible in Hide My Applist, then restart the app. Private trust policies or pinning can also prevent inspection.");
    }
    LinearLayout actions = row();
    Button curl = button("Copy as\u2026", false, () -> exportRequest(f));
    Button share =
        button(
            "Share TXT",
            false,
            () -> shareText("exchange-" + f.optString("id") + ".txt", exchangeText(f)));
    actions.addView(curl, new LinearLayout.LayoutParams(0, dp(48), 1));
    LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(0, dp(48), 1);
    ap.leftMargin = dp(8);
    actions.addView(share, ap);
    gap(summary, 12);
    summary.addView(actions);
    action(summary, "Edit & replay", () -> { replayEditor = new ReplayEditor(this); replayEditor.open(f); });
    bodySection(c, f, true);
    bodySection(c, f, false);
    action(
        c,
        "Save exchange as TXT",
        () -> saveText("exchange-" + f.optString("id") + ".txt", exchangeText(f)));
  }

  void heldDetailPage(JSONObject f) {
    LinearLayout c = scrollPage();
    LinearLayout summary = card(c, "HELD \u00b7 " + f.optString("method"));
    TextView url = text(f.optString("url"), 14, FG, true);
    url.setTextIsSelectable(true); summary.addView(url);
    heldStatus = text("Held before sending to the server.", 13, ACCENT, true);
    gap(summary, 12); summary.addView(heldStatus);
    heldForwardButton = button("Forward", true, () -> forwardHeld(f));
    gap(summary, 12);
    LinearLayout actions = row(); actions.addView(button("Edit", false, () -> editHeld(f)), new LinearLayout.LayoutParams(0, dp(48), 1));
    LinearLayout.LayoutParams next = new LinearLayout.LayoutParams(0, dp(48), 1); next.leftMargin = dp(8);
    actions.addView(heldForwardButton, next); summary.addView(actions); gap(summary, 12);
    paragraph(summary, "The client may cancel or time out while waiting. Turning intercept off releases all held requests.");
    paragraph(summary, connectionDetails(f));
    LinearLayout request = card(c, "Request headers");
    TextView h = text(headers(f.optJSONObject("requestHeaders")), 12, FG, false);
    h.setTypeface(Typeface.MONOSPACE); h.setTextIsSelectable(true); request.addView(h);
    JSONObject body = f.optJSONObject("request");
    long bytes = body == null ? 0 : body.optLong("bytes");
    paragraph(request, bytes == 0 ? "No request body."
        : (bytes < 0 ? "Body length unknown." : "Body length: " + bytes + " bytes.")
            + " The body is read when you tap Forward. Open the completed exchange to inspect its preview.");
  }

  void udpDetailPage(JSONObject f) {
    JSONObject packet = f.optJSONObject("packet"), body = f.optJSONObject("request");
    LinearLayout c = scrollPage();
    LinearLayout summary = card(c, "UDP \u00b7 " + packet.optString("decodedProtocol"));
    paragraph(summary, packet.optString("direction") + " \u00b7 " + body.optLong("bytes") + " bytes\n" + f.optString("time"));
    paragraph(summary, connectionDetails(f));
    paragraph(summary, packet.optString("direction").equals("Blocked") ? "Blocked by the TCP fallback rule. This datagram was not forwarded; its payload was not saved." : packet.optString("direction").equals("Exchange") ? "A datagram and the reply that answered it. Replies are matched by DNS transaction ID, otherwise in order." : "One datagram. Source is the app endpoint; destination is the remote endpoint. Received packets travel in the reverse direction.");
    if (body.optBoolean("truncated")) paragraph(summary, "Payload preview truncated by the configured size limit.");
    if (packet.optLong("omitted") > 0) paragraph(summary, packet.optLong("omitted") + " UDP previews omitted during this session because storage was busy. Traffic still forwarded.");
    action(summary, "Filter this app", () -> {
      selectedApp = appKey(f); selectedAppLabel = appFilterLabel(f);
      filter = ""; protocol = "UDP"; detail = null; tab = 0; render(); applyFilter();
    });
    boolean exchange = packet.optString("direction").equals("Exchange");
    payloadCard(c, exchange ? "Request datagram · " + packet.optString("decodedProtocol") : "Packet payload", body, packet.optString("decoded"));
    if (exchange) payloadCard(c, "Response datagram · " + packet.optString("responseProtocol"), f.optJSONObject("response"), packet.optString("responseDecoded"));
    action(c, "Share TXT", () -> shareText("packet-" + f.optString("id") + ".txt", packetText(f)));
    action(c, "Save packet as TXT", () -> saveText("packet-" + f.optString("id") + ".txt", packetText(f)));
  }

  void payloadCard(LinearLayout c, String title, JSONObject body, String decodedText) {
    LinearLayout payload = card(c, title);
    TextView content = text(preview(decodedText), 12, FG, false);
    content.setTypeface(Typeface.MONOSPACE); content.setTextIsSelectable(true);
    LinearLayout tabs = row();
    TextView decoded = text("Decoded", 12, ACCENT, true), textTab = text("Text", 12, ACCENT, true), hex = text("Hex", 12, ACCENT, true);
    TextView[] all = {decoded, textTab, hex};
    for (TextView v : all) { v.setGravity(Gravity.CENTER); tabs.addView(v, new LinearLayout.LayoutParams(0, dp(48), 1)); }
    selectBodyTab(all, decoded);
    decoded.setOnClickListener(v -> {selectBodyTab(all, decoded); content.setText(preview(decodedText));});
    textTab.setOnClickListener(v -> {selectBodyTab(all, textTab); content.setText(body.optString("text").isEmpty() ? "No readable text. Use Decoded or Hex." : preview(body.optString("text")));});
    hex.setOnClickListener(v -> {selectBodyTab(all, hex); content.setText(packetHex(body, 8192));});
    payload.addView(tabs); gap(payload, 12); payload.addView(content);
    action(payload, "Copy displayed view", () -> copy("UDP packet", content.getText().toString()));
    action(payload, "Copy payload Base64", () -> copy("UDP payload", body.optString("base64")));
  }

  static String packetHex(JSONObject body, int limit) {
    byte[] data = android.util.Base64.decode(body.optString("base64"), 0);
    StringBuilder out = new StringBuilder();
    for (int i=0; i<Math.min(data.length,limit); i++) {
      if (i%16==0) out.append(String.format(Locale.ROOT,"%06x  ",i));
      out.append(String.format(Locale.ROOT,"%02x ",data[i]&255));
      if (i%16==15) out.append('\n');
    }
    if (data.length>limit) out.append("\n[Hex display limited; TXT export includes full saved payload.]");
    return out.length()==0 ? "(empty datagram)" : out.toString();
  }

  String replyText(JSONObject f) {
    JSONObject p=f.optJSONObject("packet"), r=f.optJSONObject("response");
    return "\n\n=== Response (" + p.optString("responseProtocol") + ", " + r.optLong("bytes") + " bytes, " + f.optLong("duration") + " ms) ===\n\nDecoded\n" + p.optString("responseDecoded")
        + "\n\nText\n" + r.optString("text") + "\n\nHex\n" + packetHex(r,65535) + "\n\nBase64\n" + r.optString("base64");
  }

  String packetText(JSONObject f) {
    JSONObject p=f.optJSONObject("packet"), b=f.optJSONObject("request");
    return "MITMy UDP packet\n" + f.optString("time") + "\n" + p.optString("direction") + " \u00b7 " + p.optString("decodedProtocol") + "\n" + connectionDetails(f)
        + "\nBytes: " + b.optLong("bytes") + "\nPreview truncated: " + b.optBoolean("truncated")
        + "\nSession previews omitted: " + p.optLong("omitted") + "\n\nDecoded\n" + p.optString("decoded")
        + "\n\nText\n" + b.optString("text") + "\n\nHex\n" + packetHex(b,65535) + "\n\nBase64\n" + b.optString("base64")
        + (p.optString("direction").equals("Exchange") ? replyText(f) : "");
  }

  void bodySection(LinearLayout c, JSONObject f, boolean req) {
    String k = req ? "request" : "response";
    JSONObject b = f.optJSONObject(k);
    if (b == null) b = new JSONObject();
    final JSONObject body = b;
    LinearLayout box = card(c, req ? "Request" : "Response");
    LinearLayout tabs = row();
    TextView headerToggle = text("Headers", 12, ACCENT, true),
        bodyToggle = text("Decoded body", 12, ACCENT, true),
        rawToggle = text("Raw / hex", 12, ACCENT, true);
    TextView[] bodyTabs = {headerToggle, bodyToggle, rawToggle};
    for (TextView t : new TextView[] {headerToggle, bodyToggle, rawToggle}) {
      t.setGravity(Gravity.CENTER);
      ripple(t, SOFT, 10);
      LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, dp(48), 1);
      if (tabs.getChildCount() > 0) tp.leftMargin = dp(8);
      tabs.addView(t, tp);
    }
    box.addView(tabs);
    gap(box, 8);
    TextView meta =
        text(
            body.optLong("bytes")
                + " bytes"
                + (body.optBoolean("truncated") ? " · PREVIEW TRUNCATED" : ""),
            11,
            body.optBoolean("truncated") ? RED : MUTED,
            false);
    box.addView(meta);
    if (!body.optString("note").isEmpty()) {
      gap(box, 6);
      paragraph(box, body.optString("note"));
    }
    gap(box, 10);
    TextView content =
        text(
            body.optString("text").isEmpty() ? "(empty body)" : preview(body.optString("text")),
            12,
            FG,
            false);
    content.setTypeface(Typeface.MONOSPACE);
    content.setTextIsSelectable(true);
    content.setLineSpacing(dp(2), 1);
    box.addView(content);
    selectBodyTab(bodyTabs, bodyToggle);
    headerToggle.setOnClickListener(
        v -> {
          selectBodyTab(bodyTabs, headerToggle);
          content.setText(preview(headers(f.optJSONObject(k + "Headers"))));
        });
    bodyToggle.setOnClickListener(
        v -> {
          selectBodyTab(bodyTabs, bodyToggle);
          content.setText(
              body.optString("text").isEmpty() ? "(empty body)" : preview(body.optString("text")));
        });
    rawToggle.setOnClickListener(
        v -> {
          selectBodyTab(bodyTabs, rawToggle);
          try {
            byte[] data = android.util.Base64.decode(body.optString("base64"), 0);
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < Math.min(data.length, 8192); i++) {
              if (i % 16 == 0) out.append(String.format(Locale.ROOT, "%06x  ", i));
              out.append(String.format(Locale.ROOT, "%02x ", data[i] & 255));
              if (i % 16 == 15) out.append('\n');
            }
            content.setText(out.length() == 0 ? "(empty body)" : out.toString());
          } catch (Exception ex) {
            content.setText(ex.toString());
          }
        });
    action(
        box,
        req ? "Copy request" : "Copy response",
        () ->
            copy(
                req ? "Request" : "Response",
                (req
                        ? f.optString("method") + " " + f.optString("url")
                        : f.optString("protocol") + " " + f.optInt("status"))
                    + "\n"
                    + headers(f.optJSONObject(k + "Headers"))
                    + "\n"
                    + body.optString("text")));
  }

  void selectBodyTab(TextView[] tabs, TextView selected) {
    for (TextView t : tabs) {
      ripple(t, t == selected ? ACCENT : SOFT, 10);
      t.setTextColor(t == selected ? (light ? Color.WHITE : BG) : ACCENT);
      t.setSelected(t == selected);
    }
  }

  static String preview(String s) {
    return s.length() > 32768
        ? s.substring(0, 32768)
            + "\n\n[Display limited. Copy or export for the full saved preview.]"
        : s;
  }

  static String headers(JSONObject h) {
    if (h == null) return "(no headers)\n";
    ArrayList<String> keys = new ArrayList<>();
    h.keys().forEachRemaining(keys::add);
    Collections.sort(keys);
    StringBuilder s = new StringBuilder();
    for (String k : keys) {
      JSONArray a = h.optJSONArray(k);
      if (a == null) s.append(k).append(": ").append(h.optString(k)).append('\n');
      else
        for (int j = 0; j < a.length(); j++)
          s.append(k).append(": ").append(a.optString(j)).append('\n');
    }
    return s.toString();
  }

  static String quote(String s) {
    return "'" + s.replace("'", "'\"'\"'") + "'";
  }

  void copyCurl(JSONObject f) {
    JSONObject b = f.optJSONObject("request");
    if (b != null && b.optBoolean("truncated")) {
      notice(
          "Body preview is incomplete",
          "Increase the body limit and capture this request again to export a complete cURL"
              + " command.");
      return;
    }
    StringBuilder s =
        new StringBuilder(
            "curl --path-as-is -X "
                + quote(f.optString("method"))
                + " "
                + quote(f.optString("url")));
    JSONObject h = f.optJSONObject("requestHeaders");
    if (h != null)
      for (Iterator<String> it = h.keys(); it.hasNext(); ) {
        String k = it.next();
        if (k.equalsIgnoreCase("content-length")
            || k.equalsIgnoreCase("transfer-encoding")
            || k.equalsIgnoreCase("connection")) continue;
        JSONArray a = h.optJSONArray(k);
        if (a != null)
          for (int i = 0; i < a.length(); i++)
            s.append(" -H ").append(quote(k + ": " + a.optString(i)));
      }
    if (b != null && b.optLong("bytes") > 0) {
      s.append(" --data-binary @-");
      s.insert(0, "printf %s " + quote(b.optString("base64")) + " | base64 -d | ");
    }
    copy("cURL (POSIX shell)", s.toString());
  }

  static String exchangeText(JSONObject f) {
    JSONObject req = f.optJSONObject("request"), res = f.optJSONObject("response");
    return "MITMy\n"
        + connectionDetails(f) + "\n"
        + f.optString("time")
        + "\n"
        + f.optString("method")
        + " "
        + f.optString("url")
        + "\nClient: "
        + f.optString("protocol")
        + " | Upstream: "
        + f.optString("upstream")
        + "\nStatus: "
        + f.optInt("status")
        + " | Duration: "
        + f.optLong("duration")
        + " ms\nError: "
        + f.optString("error")
        + "\n\nREQUEST\n"
        + headers(f.optJSONObject("requestHeaders"))
        + "\n"
        + (req == null ? "" : req.optString("text") + "\n" + req.optString("note"))
        + "\n\nRESPONSE\n"
        + headers(f.optJSONObject("responseHeaders"))
        + "\n"
        + (res == null ? "" : res.optString("text") + "\n" + res.optString("note"))
        + "\n";
  }

  void copy(String label, String s) {
    if (s.length() > 350000) {
      notice("Too large for clipboard", "Use Share TXT or Save TXT for this exchange.");
      return;
    }
    ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
        .setPrimaryClip(ClipData.newPlainText(label, s));
    Toast.makeText(this, "Copied " + label, Toast.LENGTH_SHORT).show();
  }

  void settingsPage() {
    LinearLayout c = scrollPage();
    LinearLayout appearance = card(c, "Appearance");
    setting(appearance, "Theme", prefs.getString("theme", "Dark"), () -> choose("Appearance", new String[]{"Dark", "Light", "System"}, i -> {
      prefs.edit().putString("theme", new String[]{"Dark", "Light", "System"}[i]).apply();
      recreate();
    }));
    LinearLayout traffic = card(c, "Traffic list");
    toggle(traffic, "Compact request rows", "Fit more requests on screen", "compactRows", true, false);
    toggle(traffic, "Show destination metadata", "IP address and hostname source in each row", "showDestination", false, false);
    toggle(traffic, "Remember filters", "Restore search, app and protocol on next launch", "rememberFilters", true, false);
    toggle(traffic, "Follow newest at top", "Follow new traffic only when already at the top", "followNewest", true, false);
    paragraph(traffic, "Your reading position is kept when you open a request, switch tabs or rotate. The filter panel remembers whether it is collapsed.");
    action(traffic, "Export traffic", this::chooseTrafficExport);
    LinearLayout mode = card(c, "Capture");
    setting(
        mode,
        "Mode",
        prefs.getString("mode", "vpn").equals("vpn") ? "On-device VPN" : "Explicit proxy",
        () ->
            choose(
                "Capture mode",
                new String[] {"On-device VPN \u00b7 TCP + UDP / QUIC", "Explicit proxy · TCP HTTP"},
                i -> prefs.edit().putString("mode", i == 0 ? "vpn" : "proxy").apply()));
    toggle(mode, "Save UDP packets", "VPN only \u00b7 DNS, NTP, STUN, text & hex", "captureUdp", true, false);
    toggle(mode, "Intercept HTTP/3", "QUIC on selected UDP ports · VPN only", "http3", true, false);
    setting(
        mode,
        "Intercepted ports",
        prefs.getString("ports", "80,443,8080,8443"),
        () -> edit("Intercepted ports", "ports", "80,443,8080,8443", false));
    setting(
        mode,
        "Local proxy port",
        "127.0.0.1:" + prefs.getInt("proxyPort", 8088),
        () -> number("Local proxy port", "proxyPort", 8088, 1024, 65535));
    setting(
        mode,
        "DNS server",
        prefs.getString("dns", "1.1.1.1"),
        () -> edit("DNS server IP address", "dns", "1.1.1.1", false));
    paragraph(
        mode,
        "Settings take effect on the next capture. VPN mode captures other apps; explicit proxy"
            + " mode requires the client to use the address above.");
    LinearLayout fallback = card(c, "TCP fallback");
    String blockedApps = prefs.getString("udpBlockedApps", "").trim();
    setting(fallback, "TCP fallback apps", blockedApps.isEmpty() ? "None selected" : blockedApps.split(",").length + " selected",
        () -> startActivity(new Intent(this, ExcludedAppsActivity.class).putExtra("selectionMode", "udp")));
    toggle(fallback, "Keep UDP DNS", "Allow name lookups on port 53", "keepUdpDns", true, false);
    paragraph(fallback, "Blocks UDP for selected apps while the VPN is running, including QUIC / HTTP/3. Apps that support it retry over TCP. Restart capture and reopen the selected app after saving. Excluded apps bypass this rule; shared-UID apps share the rule. Connections with an unknown app owner stay allowed.");
    LinearLayout tls = card(c, "TLS & scope");
    toggle(
        tls,
        "Verify upstream certificates",
        "Keep server identity checks enabled",
        "insecure",
        false,
        true);
    setting(
        tls,
        "Excluded applications",
        "Packages that bypass the VPN",
        () -> startActivity(new Intent(this, ExcludedAppsActivity.class)));
    setting(
        tls,
        "Bypass destination IPs",
        prefs.getString("bypass", "").isEmpty() ? "None" : prefs.getString("bypass", ""),
        () -> edit("Bypass IP addresses (comma-separated)", "bypass", "", false));
    paragraph(
        tls,
        "Exclusions pass traffic without inspection. Certificate pinning is not bypassed. Only one"
            + " Android VPN can run at a time.");
    LinearLayout storage = card(c, "Storage & previews");
    setting(
        storage,
        "Body preview limit",
        prefs.getInt("bodyLimit", 262144) / 1024 + " KiB per body",
        () ->
            choose(
                "Body preview limit",
                new String[] {"64 KiB", "256 KiB", "1 MiB"},
                i ->
                    prefs
                        .edit()
                        .putInt("bodyLimit", new int[] {65536, 262144, 1048576}[i])
                        .apply()));
    setting(
        storage,
        "Retained exchanges",
        String.valueOf(prefs.getInt("flowLimit", 3000)),
        () -> number("Retained exchanges", "flowLimit", 3000, 10, 3000));
    setting(storage, "Storage limit", prefs.getInt("storageMiB", 512) + " MiB",
        () -> number("Storage limit (MiB)", "storageMiB", 512, 32, 2048));
    paragraph(
        storage,
        "Up to 3,000 saved exchanges, subject to the storage limit (512 MiB by default). Oldest entries are removed first. Changes apply on the next capture. Larger bodies keep flowing; only the saved preview is limited."
            + " gzip, deflate, Brotli and zstd are decoded. JSON is formatted; binary bodies have a"
            + " hex view.");
    action(storage, "Export all saved requests", () -> chooseExportFormat(flows, "All apps"));
    action(
        storage,
        "Clear captured exchanges",
        () ->
            new AlertDialog.Builder(this)
                .setTitle("Clear captured traffic?")
                .setMessage("Deletes the saved requests and responses on this device.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (a, b) -> clearFlows())
                .show());
    String version = "";
    try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
    LinearLayout about = card(c, "MitMy " + version);
    action(
        about,
        "Open-source licenses",
        () ->
            io.execute(
                () -> {
                  try (InputStream in = getAssets().open("NOTICES.txt")) {
                    String n = new String(readAll(in), StandardCharsets.UTF_8);
                    runOnUiThread(() -> notice("Open-source licenses", n));
                  } catch (Exception ignored) {
                  }
                }));
    paragraph(
        about,
        "Local Go engine · quic-go + gVisor\n"
            + "HTTP/1.0 · HTTP/1.1 · HTTP/2 · HTTP/3\n\n"
            + "Live streams are saved when they finish. WebSocket handshakes are captured; upgraded"
            + " frames are forwarded without decoding. HTTP/3 requires the client to use QUIC and"
            + " trust this CA. cURL exports use POSIX shell syntax.");
    action(
        about,
        "View engine diagnostics",
        () ->
            io.execute(
                () -> {
                  String s;
                  try {
                    s = CaptureService.read(new File(CaptureService.dir(this), "engine.log"));
                  } catch (Exception e) {
                    s = "No engine log yet.";
                  }
                  String out = s;
                  runOnUiThread(() -> notice("Engine diagnostics", out));
                }));
  }

  void setting(LinearLayout p, String title, String value, Runnable r) {
    LinearLayout v = col();
    v.setMinimumHeight(dp(64));
    pad(v, 0, 10);
    v.addView(text(title, 13, FG, true));
    gap(v, 4);
    TextView t = text(value, 11, MUTED, false);
    t.setMaxLines(2);
    v.addView(t);
    v.setOnClickListener(w -> r.run());
    v.setFocusable(true);
    p.addView(v, lp(-1, -2));
    View line = new View(this);
    line.setBackgroundColor(LINE);
    p.addView(line, lp(-1, 1));
  }

  void toggle(LinearLayout p, String title, String hint, String key, boolean def, boolean inverse) {
    LinearLayout r = row();
    LinearLayout l = col();
    l.addView(text(title, 13, FG, true));
    gap(l, 4);
    l.addView(text(hint, 11, MUTED, false));
    r.addView(l, new LinearLayout.LayoutParams(0, -2, 1));
    Switch s = new Switch(this);
    s.setContentDescription(title);
    s.setChecked(prefs.getBoolean(key, def) ^ inverse);
    s.setMinimumHeight(dp(56));
    s.setOnCheckedChangeListener(
        (v, on) -> {
          if (inverse && !on) {
            new AlertDialog.Builder(this)
                .setTitle("Disable server verification?")
                .setMessage(
                    "Upstream servers with invalid or untrusted certificates will be accepted"
                        + " during testing.")
                .setNegativeButton("Cancel", (a, b) -> s.setChecked(true))
                .setPositiveButton("Disable", (a, b) -> prefs.edit().putBoolean(key, true).apply())
                .show();
          } else prefs.edit().putBoolean(key, on ^ inverse).apply();
        });
    r.addView(s);
    pad(r, 0, 10);
    l.setPadding(0, 0, dp(12), 0);
    r.setMinimumHeight(dp(76));
    p.addView(r, lp(-1, -2));
  }

  interface Choice {
    void set(int i);
  }

  int tint(int color) { return (color & 0x00ffffff) | (light ? 0x16000000 : 0x20000000); }

  int methodColor(String method) {
    switch (method.toUpperCase(Locale.ROOT)) {
      case "GET": return GREEN;
      case "POST": return light ? 0xff996000 : 0xffffcd7a;
      case "PUT": return light ? 0xff2464ad : 0xff8cc8ff;
      case "PATCH": return ACCENT;
      case "DROP":
      case "DELETE": return RED;
      case "HEAD": return light ? 0xff08776e : 0xff79dbcf;
      case "OPTIONS": return light ? 0xff8d497d : 0xffe3a8d5;
      case "UDP": return light ? 0xff996000 : 0xffffcd7a;
      default: return MUTED;
    }
  }

  int protocolColor(String protocol) {
    if (protocol.startsWith("HTTP/1")) return light ? 0xff2464ad : 0xff8cc8ff;
    if (protocol.startsWith("HTTP/2")) return ACCENT;
    if (protocol.startsWith("HTTP/3")) return light ? 0xff08776e : 0xff79dbcf;
    if (protocol.startsWith("UDP")) return light ? 0xff996000 : 0xffffcd7a;
    return MUTED;
  }

  View choiceRow(String label, boolean selected) {
    LinearLayout row = row(); pad(row, 14, 12); row.setMinimumHeight(dp(56));
    ripple(row, selected ? SOFT : BG, 14); row.setSelected(selected);
    String[] lines = label.split("\n", 2);
    LinearLayout words = col();
    TextView title = text(lines[0], 13, selected ? ACCENT : FG, selected);
    title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END); words.addView(title);
    if (lines.length > 1) { gap(words, 3); TextView sub = text(lines[1], 11, MUTED, false); sub.setMaxLines(2); sub.setEllipsize(TextUtils.TruncateAt.MIDDLE); words.addView(sub); }
    row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
    if (selected) { TextView check = text("✓", 18, ACCENT, true); check.setGravity(Gravity.CENTER); row.addView(check, lp(32, 32)); }
    row.setContentDescription(label + (selected ? ", selected" : ""));
    return row;
  }

  void themedChoices(String title, String[] values, int selected, Choice ch) {
    ThemeDialog dialog = new ThemeDialog(this, title, 152 + values.length * 64);
    ListView options = new ListView(this); options.setDivider(null); options.setDividerHeight(dp(6));
    options.setAdapter(new BaseAdapter() {
      public int getCount() { return values.length; }
      public Object getItem(int p) { return values[p]; }
      public long getItemId(int p) { return p; }
      public View getView(int p, View recycled, ViewGroup parent) { return choiceRow(values[p], p == selected); }
    });
    options.setOnItemClickListener((parent, view, i, id) -> { dialog.dismiss(); ch.set(i); });
    dialog.body(options); dialog.action("Cancel", false, dialog::dismiss); dialog.show();
    if (selected >= 0) options.setSelection(selected);
  }

  void choose(String title, String[] values, Choice ch) {
    themedChoices(title, values, -1, i -> { ch.set(i); render(); });
  }

  void number(String title, String key, int def, int min, int max) {
    EditText e = input(String.valueOf(prefs.getInt(key, def)));
    e.setInputType(2);
    AlertDialog d =
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(e)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create();
    d.setOnShowListener(
        v ->
            d.getButton(-1)
                .setOnClickListener(
                    w -> {
                      try {
                        int n = Integer.parseInt(e.getText().toString());
                        if (n < min || n > max) throw new Exception();
                        prefs.edit().putInt(key, n).apply();
                        d.dismiss();
                        render();
                      } catch (Exception ex) {
                        e.setError("Use " + min + "–" + max);
                      }
                    }));
    d.show();
  }

  EditText input(String value) {
    EditText e = new EditText(this);
    e.setText(value);
    e.setTextColor(FG);
    e.setTextSize(14);
    e.setTypeface(regular); e.setIncludeFontPadding(false);
    pad(e, 22, 14);
    e.setSelectAllOnFocus(true);
    return e;
  }

  void edit(String title, String key, String def, boolean unused) {
    EditText e = input(prefs.getString(key, def));
    AlertDialog d =
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(e)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create();
    d.setOnShowListener(
        v ->
            d.getButton(-1)
                .setOnClickListener(
                    w -> {
                      String s = e.getText().toString().trim();
                      try {
                        if (key.equals("ports")) {
                          if (s.isEmpty()) throw new Exception();
                          for (String port : s.split(",", -1)) {
                            int n = Integer.parseInt(port.trim());
                            if (n < 1 || n > 65535) throw new Exception();
                          }
                        }
                        if (key.equals("dns")
                            && !android.util.Patterns.IP_ADDRESS.matcher(s).matches())
                          throw new Exception();
                        if (key.equals("bypass") && !s.isEmpty())
                          for (String ip : s.split(",", -1))
                            if (!android.util.Patterns.IP_ADDRESS.matcher(ip.trim()).matches())
                              throw new Exception();
                        prefs.edit().putString(key, s).apply();
                        d.dismiss();
                        render();
                      } catch (Exception ex) {
                        e.setError(
                            "Enter valid "
                                + (key.equals("ports") ? "port numbers" : "IP addresses"));
                      }
                    }));
    d.show();
  }

  void clearFlows() {
    io.execute(
        () -> {
          try {
            if (CaptureService.running) {
              JSONObject
                  ready =
                      new JSONObject(
                          CaptureService.read(new File(CaptureService.dir(this), "ready.json"))),
                  cfg =
                      new JSONObject(
                          CaptureService.read(new File(CaptureService.dir(this), "config.json")));
              HttpURLConnection c =
                  (HttpURLConnection)
                      new URL("http://127.0.0.1:" + ready.getInt("port") + "/clear")
                          .openConnection();
              c.setConnectTimeout(2000);
              c.setReadTimeout(3000);
              c.setRequestMethod("POST");
              c.setRequestProperty("Authorization", "Bearer " + cfg.getString("token"));
              if (c.getResponseCode() != 200) throw new IOException("Clear failed");
              c.disconnect();
            } else {
              File[] files =
                  new File(CaptureService.dir(this), "flows")
                      .listFiles((d, n) -> n.endsWith(".json"));
              if (files != null) for (File f : files) Files.delete(f.toPath());
            }
            runOnUiThread(
                () -> {
                  flows.clear();
                  applyFilter();
                  updateStatus();
                  Toast.makeText(this, "Traffic cleared", Toast.LENGTH_SHORT).show();
                });
          } catch (Exception e) {
            runOnUiThread(() -> notice("Clear failed", e.toString()));
          }
        });
  }

  static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    return out.toByteArray();
  }

  void exportCert(String ext) {
    io.execute(
        () -> {
          try {
            CaptureService.initCA(this);
            File f =
                makeExport(
                    "MITMy-CA." + ext,
                    Files.readAllBytes(new File(CaptureService.dir(this), "ca." + ext).toPath()));
            runOnUiThread(
                () ->
                    exportDialog(
                        f, ext.equals("cer") ? "application/pkix-cert" : "application/x-pem-file"));
          } catch (Exception e) {
            runOnUiThread(() -> notice("Export failed", e.toString()));
          }
        });
  }

  File makeExport(String name, byte[] data) throws IOException {
    File d = new File(getCacheDir(), "exports");
    d.mkdirs();
    File[] fs = d.listFiles();
    if (fs != null) {
      Arrays.sort(fs, Comparator.comparingLong(File::lastModified));
      long size = 0;
      for (File f : fs) size += f.length();
      for (File f : fs)
        if (size > 64 * 1024 * 1024) {
          size -= f.length();
          f.delete();
        }
    }
    File f = new File(d, name);
    Files.write(f.toPath(), data);
    return f;
  }

  void exportDialog(File f, String mime) {
    new AlertDialog.Builder(this)
        .setTitle(f.getName())
        .setItems(
            new String[] {"Save to device", "Share file"},
            (a, i) -> {
              if (i == 0) save(f, mime);
              else share(f, mime);
            })
        .show();
  }

  void share(File f, String mime) {
    Uri uri = Uri.parse("content://dev.iqoo.capture.exports/" + f.getName());
    Intent i =
        new Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    i.setClipData(ClipData.newRawUri("Export", uri));
    startActivity(Intent.createChooser(i, "Share capture"));
  }

  void save(File f, String mime) {
    pendingSave = f;
    pendingType = mime;
    startActivityForResult(
        new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .setType(mime)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_TITLE, f.getName()),
        SAVE);
  }

  void shareText(String name, String s) {
    io.execute(
        () -> {
          try {
            File f = makeExport(name, s.getBytes(StandardCharsets.UTF_8));
            runOnUiThread(() -> share(f, "text/plain"));
          } catch (Exception e) {
            runOnUiThread(() -> notice("Export failed", e.toString()));
          }
        });
  }

  void saveText(String name, String s) {
    io.execute(
        () -> {
          try {
            File f = makeExport(name, s.getBytes(StandardCharsets.UTF_8));
            runOnUiThread(() -> save(f, "text/plain"));
          } catch (Exception e) {
            runOnUiThread(() -> notice("Export failed", e.toString()));
          }
        });
  }

  void chooseTrafficExport() {
    hideKeyboard();
    int completed = 0;
    for (JSONObject f : filtered) if (!f.optBoolean("pending")) completed++;
    themedChoices("Export traffic", new String[] {"Current filtered list (" + completed + ")", "Choose an app…", "All saved requests (" + flows.size() + ")"}, -1, i -> {
          if (i == 1) chooseApp(true);
          else chooseExportFormat(i == 0 ? filtered : flows, i == 0 ? selectedAppLabel + "-filtered" : "All apps");
        });
  }

  void chooseExportFormat(List<JSONObject> selection, String label) {
    // Snapshot IDs now; polling or filter edits cannot change the export scope.
    ArrayList<String> ids = new ArrayList<>();
    for (JSONObject f : selection) if (!f.optBoolean("pending")) ids.add(f.optString("id"));
    if (ids.isEmpty()) { notice("Nothing to export", "This selection has no completed saved requests. Held requests can be exported after they finish."); return; }
    themedChoices("Export " + label, new String[] {"TXT · " + ids.size() + " requests", "JSON · " + ids.size() + " requests"}, -1, i -> exportTraffic(ids, label, i == 1));
  }

  void exportTraffic(ArrayList<String> ids, String label, boolean json) {
    Toast.makeText(this, "Preparing " + ids.size() + " saved requests…", Toast.LENGTH_SHORT).show();
    io.execute(() -> {
      File output = null;
      try {
        String safe = label.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 60) safe = safe.substring(0, 60);
        output = makeExport("mitmy-" + safe + "-" + System.currentTimeMillis() + (json ? ".json" : ".txt"), new byte[0]);
        int saved = 0, expired = 0;
        File dir = new File(CaptureService.dir(this), "flows");
        try (Writer w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(output), StandardCharsets.UTF_8))) {
          if (json) w.write("{\"format\":\"MITMy-1\",\"scope\":" + JSONObject.quote(label) + ",\"flows\":[");
          else w.write("MITMy · " + label + "\nSaved body previews; bodies may be truncated by capture limits.\n\n");
          for (String id : ids) {
            if (!id.matches("[a-zA-Z0-9._-]+")) throw new IOException("Invalid saved request ID");
            JSONObject full;
            try { full = new JSONObject(CaptureService.read(new File(dir, id + ".json"))); }
            catch (FileNotFoundException | NoSuchFileException e) { expired++; continue; }
            if (json) { if (saved > 0) w.write(","); w.write(full.toString()); }
            else w.write((full.optJSONObject("packet") != null ? packetText(full) : exchangeText(full)) + "\n----------------------------------------\n");
            saved++;
          }
          if (json) w.write("],\"exported\":" + saved + ",\"expired\":" + expired + "}");
          else w.write("Exported: " + saved + " · Expired before export: " + expired + "\n");
        }
        if (saved == 0) { output.delete(); throw new IOException("These requests expired before export. Refresh the list and try again."); }
        File result = output; int done = saved, skipped = expired;
        runOnUiThread(() -> {
          Toast.makeText(this, "Exported " + done + " requests" + (skipped == 0 ? "" : "; " + skipped + " expired"), Toast.LENGTH_LONG).show();
          exportDialog(result, json ? "application/json" : "text/plain");
        });
      } catch (Exception e) {
        if (output != null) output.delete();
        runOnUiThread(() -> notice("Export failed", e.toString()));
      }
    });
  }

  @Override
  protected void onActivityResult(int req, int result, Intent data) {
    super.onActivityResult(req, result, data);
    if (req == VPN && result == RESULT_OK) begin();
    if (req == SAVE && result == RESULT_OK && data != null && pendingSave != null) {
      File f = pendingSave;
      Uri uri = data.getData();
      io.execute(
          () -> {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
              if (out == null) throw new IOException("No output stream");
              Files.copy(f.toPath(), out);
              runOnUiThread(() -> Toast.makeText(this, "File saved", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
              runOnUiThread(() -> notice("Save failed", e.toString()));
            }
          });
    }
  }

  void notice(String title, String msg) {
    TextView t = text(msg, 13, FG, false);
    t.setTextIsSelectable(true);
    pad(t, 20, 12);
    ScrollView s = new ScrollView(this);
    s.addView(t);
    new AlertDialog.Builder(this).setTitle(title).setView(s).setPositiveButton("OK", null).show();
  }

  @Override
  public void onBackPressed() {
    if (detail != null) {
      detail = null;
      tab = 0;
      render();
    } else if (tab != 0) {
      tab = 0;
      render();
    } else super.onBackPressed();
  }

  class IconView extends View {
    String name;
    int color = ACCENT;
    Paint p = new Paint(3);

    IconView(String n) {
      super(MainActivity.this);
      name = n;
    }

    protected void onDraw(Canvas c) {
      super.onDraw(c);
      if (name.equals("intercept") || name.equals("forward")) {
        p.setColor(color); p.setStyle(Paint.Style.FILL); p.setTypeface(semibold);
        p.setTextAlign(Paint.Align.CENTER); p.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity);
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(name.equals("intercept") ? "Intrc" : "Fwd", getWidth()/2f, getHeight()/2f - (fm.ascent + fm.descent)/2f, p);
        return;
      }
      String resource;
      switch (name) {
        case "traffic": resource = "activity"; break;
        case "cert": resource = "shield_check"; break;
        case "filter": resource = "sliders_horizontal"; break;
        case "export": resource = "download"; break;
        case "newest": resource = "arrow_up_to_line"; break;
        case "reset": resource = "x"; break;
        case "back": resource = "arrow_left"; break;
        default: resource = "settings_2";
      }
      int id = getResources().getIdentifier("lucide_" + resource, "drawable", getPackageName());
      Drawable icon = getDrawable(id).mutate(); icon.setTint(color);
      int size = Math.min(dp(24), Math.min(getWidth(), getHeight()));
      int x = (getWidth() - size)/2, y = (getHeight() - size)/2;
      icon.setBounds(x, y, x + size, y + size); icon.draw(c);
    }
  }
}
