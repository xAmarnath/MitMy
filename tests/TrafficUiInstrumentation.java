package dev.iqoo.capture;

import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Device regressions against the signed release. Does not start capture or change saved flows. */
public class TrafficUiInstrumentation extends Instrumentation {
  volatile MainActivity a;
  final StringBuilder report = new StringBuilder();
  void check(boolean value, String label) {
    if (!value) throw new AssertionError(label);
    report.append("PASS ").append(label).append('\n');
    Bundle progress = new Bundle(); progress.putString("stream", "PASS " + label + "\n"); sendStatus(1, progress);
  }
  void main(Runnable r) { runOnMainSync(r); waitForIdleSync(); SystemClock.sleep(200); }
  void drain() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    main(() -> a.io.execute(done::countDown));
    if (!done.await(15, TimeUnit.SECONDS)) throw new AssertionError("I/O timeout");
    waitForIdleSync(); SystemClock.sleep(400);
  }
  String firstId() { return a.filtered.get(a.list.getFirstVisiblePosition()).optString("id"); }
  int offset() { return a.list.getChildAt(0).getTop() - a.list.getPaddingTop(); }
  File newest(String suffix) {
    File[] files = new File(a.getCacheDir(), "exports").listFiles((d,n) -> n.startsWith("mitmy-UI-test-") && n.endsWith(suffix));
    if (files == null || files.length == 0) throw new AssertionError("Missing export");
    return Collections.max(Arrays.asList(files), Comparator.comparingLong(File::lastModified));
  }
  public void onCreate(Bundle b) { super.onCreate(b); start(); }
  public void callActivityOnCreate(Activity activity, Bundle b) {
    super.callActivityOnCreate(activity, b);
    if (activity instanceof MainActivity) a=(MainActivity) activity;
  }
  void recreateScreen() throws Exception {
    MainActivity before=a;
    main(a::recreate);
    long until=SystemClock.uptimeMillis()+8000;
    while(a==before && SystemClock.uptimeMillis()<until) SystemClock.sleep(100);
    if(a==before) throw new AssertionError("Activity was not recreated");
    drain();
  }
  void editorAndThemeChecks() throws Exception {
    main(() -> {a.resetFilters();if(!a.filtersExpanded)a.toggleFilters();});
    check(a.appFilterButton.getGravity()==Gravity.CENTER && !a.appFilterButton.getIncludeFontPadding(), "App selector text is centered without font padding");
    check(a.methodColor("GET")!=a.methodColor("POST") && a.methodColor("POST")!=a.methodColor("DELETE"), "HTTP methods have distinct semantic colors");
    check(a.protocolColor("HTTP/1.1")!=a.protocolColor("HTTP/2.0") && a.protocolColor("HTTP/2.0")!=a.protocolColor("UDP"), "Protocol colors distinguish HTTP versions and UDP");
    JSONObject held=new JSONObject().put("heldId","ui-only-held").put("method","POST").put("url","http://example.test/held");
    JSONObject originalBody=new JSONObject().put("base64",Base64.getEncoder().encodeToString("{\"original\":true}".getBytes(StandardCharsets.UTF_8))).put("bytes",17);
    main(() -> {a.replayEditor=new ReplayEditor(a);a.replayEditor.restore(held);a.replayEditor.applyHeldBody(originalBody);a.replayEditor.updateBodyMode();});
    ReplayEditor editor=a.replayEditor;
    check(editor.dialog instanceof ThemeDialog && editor.isShowing(),"Held editor uses MITMy themed modal");
    check(editor.replaceBody && editor.body.isEnabled() && editor.body.getText().toString().equals("{\"original\":true}"),"Held editor displays original UTF-8 body ready to edit");
    JSONObject binaryBody=new JSONObject().put("base64","AP8=").put("bytes",2);
    main(() -> {editor.applyHeldBody(binaryBody);editor.updateBodyMode();});
    check(editor.base64 && editor.body.getText().toString().equals("AP8=") && editor.body.isEnabled(),"Binary upload opens as editable lossless Base64");
    JSONObject oversizedBody=new JSONObject().put("base64","cHJldmlldw==").put("bytes",1048576).put("truncated",true);
    main(() -> {editor.applyHeldBody(oversizedBody);editor.updateBodyMode();});
    check(!editor.replaceBody && !editor.body.isEnabled(),"Oversized body preview cannot silently replace full upload");
    main(() -> editor.transport.performClick());
    check(editor.replaceBody && editor.body.getText().length()==0 && editor.body.isEnabled(),"Replacing oversized upload starts a complete empty draft");
    main(() -> {editor.applyHeldBody(originalBody);editor.updateBodyMode();});
    main(() -> {editor.transport.performClick();editor.base64=true;editor.body.setText("unused invalid base64 %");});
    final JSONObject[] spec={null}; final Exception[] failure={null};
    main(() -> {try {spec[0]=editor.validate();}catch(Exception e){failure[0]=e;}});
    check(failure[0]==null && !spec[0].has("base64"),"Preserve mode ignores unused replacement draft");
    main(() -> {editor.transport.performClick();editor.base64=false;editor.body.setText("{\"edited\":true}");editor.method.setText("PATCH");editor.url.setText("http://example.test/changed");editor.headers.setText("X-Edited: yes");});
    main(() -> {try {spec[0]=editor.validate();}catch(Exception e){failure[0]=e;}});
    check(spec[0].getString("method").equals("PATCH") && new String(Base64.getDecoder().decode(spec[0].getString("base64")),StandardCharsets.UTF_8).equals("{\"edited\":true}"),"Held editor serializes URL, method, headers and replacement body");
    char[] large=new char[530000];Arrays.fill(large,'x');String draft=new String(large);
    main(() -> editor.body.setText(draft));
    Bundle saved=new Bundle();main(() -> a.onSaveInstanceState(saved));
    check(saved.containsKey("replayDraftFile") && !saved.containsKey("replayDraft"),"Large editor draft stored privately outside Android state transaction");
    new File(a.getCacheDir(),saved.getString("replayDraftFile")).delete();
    recreateScreen();
    check(a.replayEditor!=null && a.replayEditor.isShowing() && a.replayEditor.body.getText().toString().equals(draft)
        && a.replayEditor.heldId.equals("ui-only-held") && a.replayEditor.replaceBody,"Activity recreation restores full 530 KB held draft without resubmission");
    main(() -> {a.replayEditor.dialog.dismiss();a.tab=1;a.render();});drain();
    CertificateStatus trust=CertificateStatus.read(a);
    check(a.certStatus.getText().toString().equals(trust.title),"Certificate page displays exact active CA store status");
    main(() -> {a.tab=0;a.render();});
  }
  public void onStart() {
    Bundle result = new Bundle();
    ArrayList<JSONObject> original = null;
    Map<String, ?> settings = null;
    String originalFilter = "", originalApp = "", originalLabel = "All apps", originalProtocol = "All";
    try {
      a = (MainActivity) startActivitySync(new Intent().setClassName("dev.iqoo.capture", "dev.iqoo.capture.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      drain();
      check(!CaptureService.running, "Capture stopped before tests");
      original = new ArrayList<>(a.flows); settings = a.prefs.getAll();
      originalFilter=a.filter; originalApp=a.selectedApp; originalLabel=a.selectedAppLabel; originalProtocol=a.protocol;
      check(original.size() > 20, "Existing saved traffic available");
      main(() -> { a.prefs.edit().putBoolean("followNewest",true).putBoolean("compactRows",true).apply(); a.resetFilters(); });
      main(() -> a.list.setSelectionFromTop(12, -39));
      String anchor = firstId(); int y = offset();
      main(() -> a.openFlow(a.filtered.get(a.list.getFirstVisiblePosition() + 1)));
      drain(); check(a.detail != null, "Request opens with full details");
      main(a::onBackPressed);
      check(firstId().equals(anchor) && offset() == y, "Back restores exact request and pixel offset");
      main(() -> { a.tab=2; a.render(); });
      main(() -> { a.tab=0; a.render(); });
      check(firstId().equals(anchor) && offset() == y, "Settings round trip preserves scroll");
      main(a::toggleFilters); main(a::toggleFilters);
      check(firstId().equals(anchor) && offset() == y, "Collapsing filters preserves scroll");
      recreateScreen();
      check(firstId().equals(anchor) && offset() == y, "Activity recreation and asynchronous load preserve scroll");
      JSONObject added = new JSONObject(original.get(0).toString()).put("id", "ui-test-prepend");
      main(() -> { a.flows.add(0, added); a.applyFilter(); });
      check(firstId().equals(anchor) && offset() == y, "Live prepend preserves reading position");
      main(() -> { a.trafficScrolling=true; a.flows.add(0, added); a.applyFilter(); });
      check(a.pendingTrafficRefresh, "Updates deferred while dragging or flinging");
      main(() -> { a.trafficScrolling=false; a.pendingTrafficRefresh=false; a.flows.remove(0); a.flows.remove(0); a.applyFilter(); });
      main(() -> { a.resetTrafficPosition(); a.applyFilter(); });
      check(a.list.getFirstVisiblePosition()==0 && offset()==0, "Jump to newest resets scroll");
      main(() -> { a.flows.add(0, added); a.applyFilter(); });
      check(firstId().equals("ui-test-prepend"), "New arrivals followed at top");
      main(() -> { a.flows.remove(0); a.applyFilter(); });
      JSONObject failure=new JSONObject(original.get(0).toString()).put("id","ui-test-404").put("status",404).put("error","");
      main(() -> { a.flows.add(0,failure); a.protocol="Errors"; a.resetTrafficPosition(); a.applyFilter(); });
      check(a.filtered.contains(failure), "Errors filter includes HTTP 4xx responses");
      main(() -> { a.flows.remove(0); a.resetFilters(); a.search.setText("no-match-ui-test-6789"); });
      check(a.filtered.isEmpty() && a.emptyTitle.getText().toString().equals("No matching requests"), "Empty search offers filter reset");
      main(a::resetFilters);
      String app=MainActivity.appKey(original.get(0));
      main(() -> { a.selectedApp=app; a.selectedAppLabel=MainActivity.appLabel(a.flows.get(0)); a.resetTrafficPosition(); a.applyFilter(); });
      check(a.filtered.stream().allMatch(f -> MainActivity.appKey(f).equals(app)), "App filter contains only selected app");
      ArrayList<String> ids=new ArrayList<>();
      for (JSONObject f:a.filtered) ids.add(f.optString("id"));
      main(() -> a.exportTraffic(ids,"UI-test-app",true)); drain();
      JSONObject exported=new JSONObject(CaptureService.read(newest(".json")));
      check(exported.getInt("exported")==ids.size() && exported.getInt("expired")==0, "Per-app JSON export count");
      JSONArray records=exported.getJSONArray("flows");
      boolean fullBodies=true, appScope=true;
      for(int i=0;i<records.length();i++) {
        JSONObject f=records.getJSONObject(i);
        appScope &= MainActivity.appKey(f).equals(app);
        JSONObject saved=new JSONObject(CaptureService.read(new File(new File(CaptureService.dir(a),"flows"),f.getString("id")+".json")));
        fullBodies &= f.toString().equals(saved.toString());
      }
      check(fullBodies,"Export reloads full saved bodies and headers");
      check(appScope,"Every exported record belongs to the selected app");
      sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); waitForIdleSync();
      ArrayList<String> subset=new ArrayList<>(ids.subList(0,Math.min(2,ids.size())));
      subset.add("ui-test-expired");
      main(() -> a.exportTraffic(subset,"UI-test-filtered",false)); drain();
      String txt=CaptureService.read(newest(".txt"));
      check(txt.contains("Exported: 2") && txt.contains("Expired before export: 1"), "TXT filtered scope and expired count");
      JSONObject full=new JSONObject(CaptureService.read(new File(new File(CaptureService.dir(a),"flows"),subset.get(0)+".json")));
      check(txt.contains(full.optJSONObject("packet")!=null ? a.packetText(full) : MainActivity.exchangeText(full)), "TXT includes full retained exchange");
      sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); waitForIdleSync();
      boolean intercept=a.interceptEnabled;
      main(() -> a.interceptButton.performClick());
      check(a.interceptEnabled!=intercept && a.interceptButton.isSelected()==a.interceptEnabled, "Intercept icon toggles preference and visual state");
      main(() -> a.interceptButton.performClick());
      check(!a.forwardAllButton.isEnabled(), "Forward icon disabled with no active queue");
      main(() -> { a.prefs.edit().putBoolean("compactRows",false).putBoolean("showDestination",true).apply(); a.render(); });
      check(a.list.getChildCount()>0,"Comfortable rows and destination metadata render");
      editorAndThemeChecks();
      check(!CaptureService.running,"Capture remains stopped");
      result.putString("stream",report.toString());
    } catch(Throwable e) {
      StringWriter trace=new StringWriter(); e.printStackTrace(new PrintWriter(trace));
      result.putString("stream",report+"FAIL "+trace);
    } finally {
      if(a!=null && settings!=null) {
        final ArrayList<JSONObject> restore=original;
        final Map<String,?> savedSettings=settings;
        final String q=originalFilter, app=originalApp, label=originalLabel, proto=originalProtocol;
        main(() -> {
          SharedPreferences.Editor edit=a.prefs.edit().clear();
          for(Map.Entry<String,?> entry:savedSettings.entrySet()) {
            Object v=entry.getValue(); String k=entry.getKey();
            if(v instanceof Boolean) edit.putBoolean(k,(Boolean)v);
            else if(v instanceof Integer) edit.putInt(k,(Integer)v);
            else if(v instanceof Long) edit.putLong(k,(Long)v);
            else if(v instanceof Float) edit.putFloat(k,(Float)v);
            else if(v instanceof String) edit.putString(k,(String)v);
            else if(v instanceof Set) edit.putStringSet(k,(Set<String>)v);
          }
          edit.commit(); a.flows=restore; a.heldFlows.clear();
          a.filter=q; a.selectedApp=app; a.selectedAppLabel=label; a.protocol=proto;
          a.filtersExpanded=a.prefs.getBoolean("filtersExpanded",false);
          a.detail=null; a.tab=0; a.resetTrafficPosition(); a.render();
        });
        File[] tests=new File(a.getCacheDir(),"exports").listFiles((d,n)->n.startsWith("mitmy-UI-test-"));
        if(tests!=null) for(File f:tests) f.delete();
      }
      finish(result.getString("stream","").contains("FAIL ") ? Activity.RESULT_CANCELED : Activity.RESULT_OK,result);
    }
  }
}
