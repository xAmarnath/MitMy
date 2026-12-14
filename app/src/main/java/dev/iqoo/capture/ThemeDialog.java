package dev.iqoo.capture;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;

/** MITMy modal shell: themed typography, scrollable content and reachable actions. */
final class ThemeDialog extends Dialog {
  final MainActivity a;
  final LinearLayout root, actions;
  private View content;
  private final int desiredDp;

  ThemeDialog(MainActivity a, String title, int desiredDp) {
    super(a, a.getResources().getIdentifier(a.light ? "AppThemeLight" : "AppTheme", "style", a.getPackageName()));
    this.a = a; this.desiredDp = desiredDp;
    requestWindowFeature(Window.FEATURE_NO_TITLE);
    root = a.col(); a.pad(root, 16, 12); root.setBackground(a.bg(a.CARD, 24));
    root.setFocusableInTouchMode(true);
    TextView heading = a.text(title, 18, a.FG, true);
    heading.setGravity(Gravity.CENTER_VERTICAL); heading.setMinHeight(a.dp(44));
    root.addView(heading, a.lp(-1, -2)); a.gap(root, 8);
    actions = a.row();
    // A non-floating window receives the actual resized viewport above the IME.
    // Bound the panel inside it; never size a window from its own visible frame.
    FrameLayout viewport = new FrameLayout(a) {
      @Override protected void onMeasure(int widthSpec, int heightSpec) {
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams)root.getLayoutParams();
        p.width = Math.min(a.dp(640), Math.max(1, View.MeasureSpec.getSize(widthSpec) - a.dp(24)));
        p.height = Math.min(a.dp(desiredDp), Math.max(1, View.MeasureSpec.getSize(heightSpec) - a.dp(24)));
        super.onMeasure(widthSpec, heightSpec);
      }
    };
    viewport.addView(root, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    root.setClickable(true); viewport.setOnClickListener(v -> dismiss());
    setContentView(viewport);
    setCanceledOnTouchOutside(true);
  }

  void body(View body) {
    content = body;
    root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
    a.gap(root, 12); root.addView(actions, a.lp(-1, -2));
  }

  Button action(String text, boolean primary, Runnable onClick) {
    Button b = a.button(text, primary, onClick);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, a.dp(48), 1);
    if (actions.getChildCount() > 0) p.leftMargin = a.dp(8);
    actions.addView(b, p); return b;
  }

  @Override public void show() {
    super.show();
    Window w = getWindow();
    w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
    w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
    w.setDimAmount(.55f);
    w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    w.setLayout(-1, -1);
    root.requestFocus();
  }
}
