package dev.iqoo.capture;

import android.app.*;
import android.os.*;
import android.content.*;
import android.content.pm.*;
import android.content.res.*;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;

/** A draft selection is committed only by Save, including across rotation. */
public final class ExcludedAppsActivity extends Activity {
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final TreeSet<String> selected=new TreeSet<>();
    private final ArrayList<Entry> apps=new ArrayList<>(),visible=new ArrayList<>();
    private boolean udpMode; private String preference;
    private EditText search; private CheckBox selectedOnly; private TextView count,empty;
    private BaseAdapter adapter; private Typeface font; private int fg,muted,bg,accent; private boolean loaded;
    private static final class Entry { String pkg,label; boolean system; Drawable icon; }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String s,int size,int color){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);t.setTypeface(font);return t;}
    private Button button(String s,Runnable r){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setTypeface(font);b.setIncludeFontPadding(false);b.setGravity(Gravity.CENTER);b.setPadding(dp(12),dp(6),dp(12),dp(6));b.setMinHeight(dp(48));b.setTextColor(s.equals("Save")?bg:accent);android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();shape.setColor(s.equals("Save")?accent:(bg==0xff101116?0xff292333:0xffeee7fa));shape.setCornerRadius(dp(20));b.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x2265439c),shape,null));b.setOnClickListener(v->r.run());return b;}
    @Override public void onCreate(Bundle state){
        SharedPreferences prefs=getSharedPreferences("settings",0);String theme=prefs.getString("theme","Dark");
        boolean light=theme.equals("Light")||(theme.equals("System")&&(getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)!=Configuration.UI_MODE_NIGHT_YES);
        setTheme(getResources().getIdentifier(light?"AppThemeLight":"AppTheme","style",getPackageName()));super.onCreate(state);
        bg=light?0xfff6f5fa:0xff101116;fg=light?0xff22202a:0xfff0edf6;muted=light?0xff625c70:0xffaaa7b7;accent=light?0xff65439c:0xffc5adff;
        udpMode="udp".equals(getIntent().getStringExtra("selectionMode"));preference=udpMode?"udpBlockedApps":"excluded";
        font=Typeface.createFromAsset(getAssets(),"fonts/Poppins-Regular.ttf");
        for(String p:prefs.getString(preference,"").split(","))if(!p.trim().isEmpty())selected.add(p.trim());
        if(state!=null){selected.clear();selected.addAll(state.getStringArrayList("selected"));}
        getWindow().setStatusBarColor(bg);getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(light?View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR:0);
        LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(bg);root.setPadding(dp(16),dp(12),dp(16),dp(8));root.setFocusableInTouchMode(true);
        if(Build.VERSION.SDK_INT>=30)getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v,i)->{if(Build.VERSION.SDK_INT>=30){android.graphics.Insets b=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());v.setPadding(dp(16)+b.left,dp(12)+b.top,dp(16)+b.right,dp(8)+b.bottom);}return i;});
        setContentView(root);root.addView(text(udpMode?"TCP fallback apps":"Excluded applications",21,fg));
        root.addView(text(udpMode?"Block UDP for selected apps in VPN mode. Apps with TCP support can retry. Applies next capture.":"Selected apps bypass the VPN on the next capture. This profile only.",12,muted));
        search=new EditText(this);search.setSingleLine(true);search.setTextColor(fg);search.setHintTextColor(muted);search.setTypeface(font);search.setTextSize(14);search.setHint("Search apps or package names");search.setContentDescription("Search installed apps");root.addView(search,new LinearLayout.LayoutParams(-1,dp(52)));
        LinearLayout filters=new LinearLayout(this);filters.setGravity(Gravity.CENTER_VERTICAL);selectedOnly=new CheckBox(this);selectedOnly.setText("Selected only");selectedOnly.setTextColor(fg);selectedOnly.setButtonTintList(ColorStateList.valueOf(accent));selectedOnly.setTypeface(font);selectedOnly.setMinHeight(dp(48));filters.addView(selectedOnly,new LinearLayout.LayoutParams(0,-2,1));filters.addView(button("Clear",()->{selected.clear();filter();}));root.addView(filters);
        count=text("Loading installed apps...",12,muted);count.setPadding(0,dp(4),0,dp(8));root.addView(count);
        FrameLayout area=new FrameLayout(this);ListView list=new ListView(this);list.setDivider(null);area.addView(list,new FrameLayout.LayoutParams(-1,-1));empty=text("",14,muted);empty.setGravity(Gravity.CENTER);area.addView(empty,new FrameLayout.LayoutParams(-1,-1));list.setEmptyView(empty);root.addView(area,new LinearLayout.LayoutParams(-1,0,1));
        adapter=new BaseAdapter(){public int getCount(){return visible.size();}public Object getItem(int p){return visible.get(p);}public long getItemId(int p){return p;}public View getView(int pos,View recycled,ViewGroup parent){
            Entry e=visible.get(pos);LinearLayout row=new LinearLayout(ExcludedAppsActivity.this);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(4),dp(10),dp(4),dp(10));row.setMinimumHeight(dp(72));
            ImageView icon=new ImageView(ExcludedAppsActivity.this);icon.setImageDrawable(e.icon);icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);row.addView(icon,new LinearLayout.LayoutParams(dp(36),dp(36)));
            LinearLayout words=new LinearLayout(ExcludedAppsActivity.this);words.setOrientation(1);words.setPadding(dp(12),0,dp(4),0);TextView title=text(e.label,14,fg);title.setMaxLines(2);title.setEllipsize(TextUtils.TruncateAt.END);words.addView(title);TextView pkg=text(e.pkg+(e.system?" · System":""),12,muted);pkg.setSingleLine(true);pkg.setEllipsize(TextUtils.TruncateAt.MIDDLE);words.addView(pkg);row.addView(words,new LinearLayout.LayoutParams(0,-2,1));
            CheckBox check=new CheckBox(ExcludedAppsActivity.this);check.setChecked(selected.contains(e.pkg));check.setButtonTintList(ColorStateList.valueOf(accent));check.setClickable(false);check.setFocusable(false);check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);row.addView(check,new LinearLayout.LayoutParams(dp(48),dp(48)));row.setContentDescription(e.label+", "+e.pkg+(selected.contains(e.pkg)?(udpMode?", UDP blocked":", excluded"):(udpMode?", UDP allowed":", included")));return row;}};
        list.setAdapter(adapter);list.setOnItemClickListener((p,v,pos,id)->{String pkg=visible.get(pos).pkg;if(!selected.remove(pkg))selected.add(pkg);filter();});
        LinearLayout actions=new LinearLayout(this);LinearLayout.LayoutParams cancelParams=new LinearLayout.LayoutParams(0,-2,1);cancelParams.rightMargin=dp(8);actions.addView(button("Cancel",this::finish),cancelParams);actions.addView(button("Save",()->{prefs.edit().putString(preference,TextUtils.join(",",selected)).apply();Toast.makeText(this,"Saved. Applies on the next capture.",Toast.LENGTH_SHORT).show();finish();}),new LinearLayout.LayoutParams(0,-2,1));root.addView(actions);
        search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int c,int f){}public void onTextChanged(CharSequence s,int a,int before,int c){filter();}public void afterTextChanged(Editable e){}});selectedOnly.setOnCheckedChangeListener((b,c)->filter());
        if(state!=null){search.setText(state.getString("query",""));selectedOnly.setChecked(state.getBoolean("only"));}root.requestFocus();
        io.execute(()->{ArrayList<Entry> result=new ArrayList<>();String error=null;try{PackageManager pm=getPackageManager();for(ApplicationInfo info:pm.getInstalledApplications(0)){if(info.packageName.equals(getPackageName()))continue;Entry e=new Entry();e.pkg=info.packageName;e.label=e.pkg;e.system=(info.flags&ApplicationInfo.FLAG_SYSTEM)!=0;try{e.label=info.loadLabel(pm).toString();e.icon=info.loadIcon(pm);}catch(RuntimeException ignored){}result.add(e);}result.sort(Comparator.comparing((Entry e)->e.label,String.CASE_INSENSITIVE_ORDER).thenComparing(e->e.pkg));}catch(Exception e){error="Could not load installed apps. Reopen this screen to retry.";}final String failure=error;runOnUiThread(()->{if(isDestroyed())return;apps.addAll(result);HashSet<String> known=new HashSet<>();for(Entry e:apps)known.add(e.pkg);for(String pkg:selected)if(!known.contains(pkg)){Entry e=new Entry();e.pkg=pkg;e.label="Not installed · "+pkg;apps.add(e);}loaded=true;filter();if(failure!=null){empty.setText(failure);count.setText(failure);}});});
    }
    private void filter(){if(adapter==null)return;String q=search.getText().toString().trim().toLowerCase(Locale.ROOT);visible.clear();for(Entry e:apps)if((!selectedOnly.isChecked()||selected.contains(e.pkg))&&(e.label.toLowerCase(Locale.ROOT).contains(q)||e.pkg.toLowerCase(Locale.ROOT).contains(q)))visible.add(e);count.setText(loaded?selected.size()+" selected · "+visible.size()+" shown":"Loading installed apps...");empty.setText(loaded?"No matching apps. Clear the search or turn off Selected only.":"Loading installed apps...");adapter.notifyDataSetChanged();}
    @Override protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putStringArrayList("selected",new ArrayList<>(selected));b.putString("query",search.getText().toString());b.putBoolean("only",selectedOnly.isChecked());}
    @Override protected void onDestroy(){super.onDestroy();io.shutdownNow();}
}
