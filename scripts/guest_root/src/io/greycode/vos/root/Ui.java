package io.greycode.vos.root;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Colours (the machine's own Material You palette, light or dark) and the few views both screens use. */
final class Ui {
    final Activity a;
    final int back, card, text, sub, accent, onAccent, soft, onSoft, line;

    Ui(Activity a) {
        this.a = a;
        boolean dark = (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        boolean own = Build.VERSION.SDK_INT >= 31;
        if (dark) {
            back = own ? c(android.R.color.system_neutral1_900) : 0xFF1A1C1E;
            card = own ? c(android.R.color.system_neutral1_800) : 0xFF2A2D31;
            text = own ? c(android.R.color.system_neutral1_50) : 0xFFF0F0F3;
            sub = own ? c(android.R.color.system_neutral2_300) : 0xFFABB0B6;
            accent = own ? c(android.R.color.system_accent1_200) : 0xFFA8C7FA;
            onAccent = own ? c(android.R.color.system_accent1_800) : 0xFF062E6F;
            soft = own ? c(android.R.color.system_accent1_700) : 0xFF0842A0;
            onSoft = own ? c(android.R.color.system_accent1_100) : 0xFFD3E3FD;
        } else {
            back = own ? c(android.R.color.system_neutral1_50) : 0xFFF2F3F7;
            card = own ? c(android.R.color.system_neutral1_0) : 0xFFFFFFFF;
            text = own ? c(android.R.color.system_neutral1_900) : 0xFF1A1C1E;
            sub = own ? c(android.R.color.system_neutral2_600) : 0xFF5A5E66;
            accent = own ? c(android.R.color.system_accent1_600) : 0xFF0B57D0;
            onAccent = own ? c(android.R.color.system_accent1_0) : 0xFFFFFFFF;
            soft = own ? c(android.R.color.system_accent1_100) : 0xFFD3E3FD;
            onSoft = own ? c(android.R.color.system_accent1_900) : 0xFF041E49;
        }
        line = (sub & 0xFFFFFF) | 0x26000000;
    }

    /** Edge to edge, with bar icons that can be read on it. */
    void window() {
        a.getWindow().setStatusBarColor(0);
        a.getWindow().setNavigationBarColor(0);
        boolean light = (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
        a.getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | (light ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
    }

    private int c(int id) { return a.getColor(id); }

    int dp(float v) { return Math.round(v * a.getResources().getDisplayMetrics().density); }

    TextView text(CharSequence s, float sp, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    TextView bold(CharSequence s, float sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    LinearLayout box(int orientation) {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(orientation);
        return l;
    }

    GradientDrawable shape(int color, float top, float bottom) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        float t = dp(top), b = dp(bottom);
        d.setCornerRadii(new float[]{t, t, t, t, b, b, b, b});
        return d;
    }

    Drawable press(GradientDrawable d) { return new RippleDrawable(ColorStateList.valueOf(line | 0x33000000), d, null); }

    TextView button(String label, int color, int back, View.OnClickListener l) {
        TextView t = bold(label, 15, color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(14), dp(12), dp(14));
        t.setBackground(press(shape(back, 26, 26)));
        t.setOnClickListener(l);
        return t;
    }

    ImageView icon(Drawable d, int size) {
        ImageView v = new ImageView(a);
        v.setImageDrawable(d);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        return v;
    }

    ImageView glyph(int res, int color, int size) {
        ImageView v = icon(a.getDrawable(res), size);
        v.setImageTintList(ColorStateList.valueOf(color));
        return v;
    }

    /** Two lines beside an icon. */
    LinearLayout names(CharSequence top, CharSequence bottom, int topColor, int bottomColor) {
        LinearLayout n = box(LinearLayout.VERTICAL);
        n.addView(text(top, 16, topColor));
        TextView b = text(bottom, 13, bottomColor);
        b.setPadding(0, dp(2), 0, 0);
        n.addView(b);
        n.setPadding(dp(16), 0, dp(12), 0);
        n.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return n;
    }

    private ApplicationInfo app(int uid) {
        PackageManager pm = a.getPackageManager();
        String[] names = pm.getPackagesForUid(uid);
        if (names == null) return null;
        try {
            return pm.getApplicationInfo(names[0], 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    String name(int uid) {
        ApplicationInfo i = app(uid);
        return i == null ? "Removed app" : i.loadLabel(a.getPackageManager()).toString();
    }

    String pkg(int uid) {
        ApplicationInfo i = app(uid);
        return i == null ? "" : i.packageName;
    }

    Drawable appIcon(int uid) {
        ApplicationInfo i = app(uid);
        return i == null ? a.getPackageManager().getDefaultActivityIcon() : i.loadIcon(a.getPackageManager());
    }
}
