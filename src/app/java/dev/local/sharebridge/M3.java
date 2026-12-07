package dev.local.sharebridge;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Material 3 ("Pixel") look built from the system's Material You palette, with no support libraries.
 * All screens are code-built, so this holds the colours, type scale and the few building blocks they share.
 */
final class M3 {
    final Activity a;
    final boolean dark;
    final int bg, surface, surfaceHigh, onSurface, onSurfaceVariant, outline;
    final int primary, onPrimary, primaryContainer, onPrimaryContainer, secondaryContainer, onSecondaryContainer;

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);

    M3(Activity a) {
        this.a = a;
        dark = (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = c(dark ? android.R.color.system_neutral1_900 : android.R.color.system_neutral1_10);
        surface = c(dark ? android.R.color.system_neutral1_800 : android.R.color.system_neutral2_50);
        surfaceHigh = c(dark ? android.R.color.system_neutral2_700 : android.R.color.system_neutral2_100);
        onSurface = c(dark ? android.R.color.system_neutral1_100 : android.R.color.system_neutral1_900);
        onSurfaceVariant = c(dark ? android.R.color.system_neutral2_200 : android.R.color.system_neutral2_700);
        outline = c(dark ? android.R.color.system_neutral2_400 : android.R.color.system_neutral2_500);
        primary = c(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600);
        onPrimary = c(dark ? android.R.color.system_accent1_800 : android.R.color.system_accent1_0);
        primaryContainer = c(dark ? android.R.color.system_accent1_700 : android.R.color.system_accent1_100);
        onPrimaryContainer = c(dark ? android.R.color.system_accent1_100 : android.R.color.system_accent1_900);
        secondaryContainer = c(dark ? android.R.color.system_accent2_700 : android.R.color.system_accent2_100);
        onSecondaryContainer = c(dark ? android.R.color.system_accent2_100 : android.R.color.system_accent2_900);
    }

    private int c(int res) { return a.getColor(res); }

    int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------ window / page

    /** Edge-to-edge window with matching bar icons. Returns the root column (top bar goes first). */
    LinearLayout window(boolean scroll) {
        a.getWindow().getDecorView().setBackgroundColor(bg);
        WindowInsetsController ic = a.getWindow().getInsetsController();
        if (ic != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(dark ? 0 : light, light);
        }
        if (a.getActionBar() != null) a.getActionBar().hide();
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        a.setContentView(root);
        return root;
    }

    /** Scrollable content column below the top bar. */
    LinearLayout scrollBody(LinearLayout root) {
        ScrollView sv = new ScrollView(a);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, 0, 0, dp(24));
        sv.addView(col, new ViewGroup.LayoutParams(-1, -2));
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        return col;
    }

    /** Top app bar: optional back arrow, title, optional trailing icon. */
    LinearLayout topBar(LinearLayout root, String title, boolean back, int actionIcon, View.OnClickListener action) {
        LinearLayout bar = new LinearLayout(a);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(back ? 4 : 20), dp(8), dp(4), dp(8));
        bar.setMinimumHeight(dp(64));
        if (back) bar.addView(iconButton(R.drawable.ic_arrow_back, onSurface, v -> a.finish()));
        TextView t = text(title, 22, onSurface, false);
        t.setPadding(dp(back ? 8 : 0), 0, 0, 0);
        bar.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        if (actionIcon != 0) bar.addView(iconButton(actionIcon, onSurfaceVariant, action));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        return bar;
    }

    ImageView iconButton(int icon, int tint, View.OnClickListener l) {
        ImageView iv = new ImageView(a);
        iv.setImageResource(icon);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.CENTER);
        iv.setBackground(ripple(0, 0, true));
        iv.setOnClickListener(l);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return iv;
    }

    ImageView icon(int res, int tint, int sizeDp) {
        ImageView iv = new ImageView(a);
        iv.setImageResource(res);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    // ------------------------------------------------------------------ text

    TextView text(String s, float sp, int color, boolean medium) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(medium ? MEDIUM : REGULAR);
        return t;
    }

    TextView sectionHeader(LinearLayout parent, String s) {
        TextView t = text(s, 14, primary, true);
        t.setPadding(dp(20), dp(20), dp(20), dp(6));
        parent.addView(t);
        return t;
    }

    TextView paragraph(LinearLayout parent, String s) {
        TextView t = text(s, 14, onSurfaceVariant, false);
        t.setPadding(dp(20), dp(6), dp(20), dp(6));
        t.setLineSpacing(0, 1.15f);
        parent.addView(t);
        return t;
    }

    // ------------------------------------------------------------------ backgrounds

    GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    /** Ripple over an optional rounded fill. */
    Drawable ripple(int fill, float radiusDp, boolean borderless) {
        int rippleColor = (onSurface & 0x00FFFFFF) | 0x1F000000;
        if (borderless) return new RippleDrawable(ColorStateList.valueOf(rippleColor), null, null);
        GradientDrawable mask = rounded(0xFFFFFFFF, radiusDp);
        Drawable content = fill == 0 ? null : rounded(fill, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    // ------------------------------------------------------------------ list rows

    /** A two-line list item (title + summary) with optional leading icon and trailing view. */
    LinearLayout listItem(LinearLayout parent, int leadingIcon, String title, String summary, View trailing,
                          View.OnClickListener l) {
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.setMinimumHeight(dp(64));
        if (leadingIcon != 0) {
            ImageView ic = icon(leadingIcon, onSurfaceVariant, 24);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) ic.getLayoutParams();
            lp.rightMargin = dp(20);
            row.addView(ic, lp);
        }
        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 17, onSurface, false);
        texts.addView(t);
        if (summary != null) {
            TextView s = text(summary, 14, onSurfaceVariant, false);
            s.setPadding(0, dp(2), 0, 0);
            texts.addView(s);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailing != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = dp(16);
            row.addView(trailing, lp);
        }
        if (l != null) {
            row.setBackground(ripple(0, 0, false));
            row.setOnClickListener(l);
        }
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    Switch switchView(boolean checked) {
        Switch s = new Switch(a);
        s.setChecked(checked);
        s.setThumbTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                new int[] {onPrimary, outline}));
        s.setTrackTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                new int[] {primary, surfaceHigh}));
        s.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC);
        return s;
    }

    RadioButton radio(boolean checked) {
        RadioButton r = new RadioButton(a);
        r.setChecked(checked);
        r.setClickable(false);
        r.setFocusable(false);
        r.setButtonTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                new int[] {primary, onSurfaceVariant}));
        return r;
    }

    /** Filled tonal pill button. */
    TextView pillButton(String s, boolean filled, View.OnClickListener l) {
        TextView b = text(s, 15, filled ? onPrimary : primary, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(24), dp(10), dp(24), dp(10));
        b.setMinHeight(dp(44));
        b.setBackground(filled ? ripple(primary, 22, false) : ripple(0, 22, false));
        b.setOnClickListener(l);
        return b;
    }

    static String ellipsize(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : TextUtils.substring(s, 0, max - 1) + "…";
    }

    /** Centred content frame helper. */
    FrameLayout.LayoutParams centered(int w, int h) {
        return new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
    }

    static M3 of(Context c) { return new M3((Activity) c); }
}
