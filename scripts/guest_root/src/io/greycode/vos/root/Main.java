package io.greycode.vos.root;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Which apps have root. All others see a machine without it, unless "Hide root" is off. */
public class Main extends Activity {
    private static final class App {
        int uid;
        String pkg, name;
        Drawable icon;
    }

    private Ui ui;
    private Policy policy;
    private final List<App> apps = new ArrayList<>(), shown = new ArrayList<>();
    private Map<Integer, Policy.Use> last = new HashMap<>();
    private TextView statusTitle, statusText, empty;
    private String filter = "";

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View old, ViewGroup parent) { return row(i); }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new Ui(this);
        ui.window();
        policy = new Policy(this);

        ListView list = new ListView(this);
        list.setBackgroundColor(ui.back);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.addHeaderView(head(), null, false);
        list.setAdapter(adapter);
        list.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(ui.dp(16), in.getSystemWindowInsetTop(), ui.dp(16), in.getSystemWindowInsetBottom() + ui.dp(20));
            return in;
        });
        setContentView(list);
    }

    private View head() {
        LinearLayout h = ui.box(LinearLayout.VERTICAL);

        LinearLayout bar = ui.box(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(8), ui.dp(22), 0, ui.dp(16));
        TextView title = ui.text("Root", 32, ui.text);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        FrameLayout history = new FrameLayout(this);
        View g = ui.glyph(R.drawable.ic_history, ui.text, 24);
        history.addView(g, new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
        history.setBackground(ui.press(ui.shape(ui.card, 24, 24)));
        history.setContentDescription("History");
        history.setOnClickListener(v -> startActivity(new Intent(this, History.class)));
        bar.addView(history, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        h.addView(bar);

        boolean on = new File("/system/xbin/su").exists();
        LinearLayout status = ui.box(LinearLayout.HORIZONTAL);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(22));
        status.setBackground(ui.shape(ui.soft, 28, 28));
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(ui.shape(ui.accent, 28, 28));
        badge.addView(ui.glyph(on ? R.drawable.ic_shield : R.drawable.ic_shield_off, ui.onAccent, 28), new FrameLayout.LayoutParams(ui.dp(28), ui.dp(28), Gravity.CENTER));
        status.addView(badge, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
        LinearLayout words = ui.box(LinearLayout.VERTICAL);
        words.setPadding(ui.dp(18), 0, 0, 0);
        statusTitle = ui.bold(on ? "Root is on" : "Root is off", 20, ui.onSoft);
        statusText = ui.text(on ? "" : "Turn it on for this machine in VOS", 14, ui.onSoft);
        statusText.setPadding(0, ui.dp(3), 0, 0);
        words.addView(statusTitle);
        words.addView(statusText);
        status.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        h.addView(status);

        LinearLayout hide = ui.box(LinearLayout.HORIZONTAL);
        hide.setGravity(Gravity.CENTER_VERTICAL);
        hide.setPadding(ui.dp(20), ui.dp(16), ui.dp(16), ui.dp(16));
        hide.setBackground(ui.press(ui.shape(ui.card, 24, 24)));
        hide.addView(ui.glyph(R.drawable.ic_hidden, ui.accent, 24));
        TextView[] info = new TextView[1];
        LinearLayout names = ui.names("Hide root from other apps", "", ui.text, ui.sub);
        info[0] = (TextView) names.getChildAt(1);
        info[0].setText(hideInfo());
        hide.addView(names);
        Switch s = new Switch(this);
        s.setChecked(policy.hiding());
        s.setOnCheckedChangeListener((b, yes) -> {
            policy.hiding(yes);
            info[0].setText(hideInfo());
            count();
            Toast.makeText(this, "Apps see this the next time they start", Toast.LENGTH_SHORT).show();
        });
        hide.addView(s);
        hide.setOnClickListener(v -> s.toggle());
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, -2);
        hp.topMargin = ui.dp(12);
        h.addView(hide, hp);

        TextView section = ui.bold("Apps", 14, ui.accent);
        section.setPadding(ui.dp(20), ui.dp(26), 0, ui.dp(10));
        h.addView(section);

        LinearLayout search = ui.box(LinearLayout.HORIZONTAL);
        search.setGravity(Gravity.CENTER_VERTICAL);
        search.setPadding(ui.dp(20), 0, ui.dp(16), 0);
        search.setBackground(ui.shape(ui.card, 26, 26));
        search.addView(ui.glyph(R.drawable.ic_search, ui.sub, 22));
        EditText e = new EditText(this);
        e.setHint("Search apps");
        e.setHintTextColor(ui.sub);
        e.setTextColor(ui.text);
        e.setTextSize(16);
        e.setSingleLine(true);
        e.setBackground(null);
        e.setPadding(ui.dp(14), ui.dp(14), 0, ui.dp(14));
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(Editable t) {
                filter = t.toString().trim().toLowerCase();
                filter();
            }
        });
        search.addView(e, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.bottomMargin = ui.dp(12);
        h.addView(search, sp);

        empty = ui.text("No apps found", 15, ui.sub);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, ui.dp(30), 0, 0);
        h.addView(empty);
        return h;
    }

    private String hideInfo() {
        return policy.hiding() ? "They see a device that is not rooted" : "Off: every app can see root and ask for it";
    }

    @Override
    protected void onResume() {
        super.onResume();
        last = new HashMap<>();
        for (Policy.Use u : policy.uses()) if (!last.containsKey(u.uid)) last.put(u.uid, u);
        load();
    }

    private void load() {
        PackageManager pm = getPackageManager();
        apps.clear();
        for (ApplicationInfo a : pm.getInstalledApplications(0)) {
            // Of the ROM's own apps, those that can be opened
            boolean part = (a.flags & ApplicationInfo.FLAG_SYSTEM) != 0 && pm.getLaunchIntentForPackage(a.packageName) == null;
            if (a.uid < 10000 || part && policy.get(a.uid) == null || a.packageName.startsWith("io.greycode.vos.")) continue;
            App x = new App();
            x.uid = a.uid;
            x.pkg = a.packageName;
            x.name = a.loadLabel(pm).toString();
            x.icon = a.loadIcon(pm);
            apps.add(x);
        }
        apps.sort((a, b) -> {
            boolean p = allowed(a), q = allowed(b);
            return p != q ? (p ? -1 : 1) : a.name.compareToIgnoreCase(b.name);
        });
        filter();
        count();
    }

    private boolean allowed(App a) { return Boolean.TRUE.equals(policy.get(a.uid)); }

    private void filter() {
        shown.clear();
        for (App a : apps) if (a.name.toLowerCase().contains(filter) || a.pkg.contains(filter)) shown.add(a);
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void count() {
        if (!new File("/system/xbin/su").exists()) return;
        int n = 0;
        for (App a : apps) if (allowed(a)) n++;
        statusText.setText((n == 0 ? "No app has access" : n == 1 ? "1 app has access" : n + " apps have access") + (policy.hiding() ? ", hidden from the rest" : ""));
    }

    private View row(int i) {
        App a = shown.get(i);
        LinearLayout v = ui.box(LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setPadding(ui.dp(20), ui.dp(13), ui.dp(16), ui.dp(13));
        // One card: large corners outside, small ones between the rows
        v.setBackground(ui.press(ui.shape(ui.card, i == 0 ? 24 : 5, i == shown.size() - 1 ? 24 : 5)));
        v.addView(ui.icon(a.icon, 42));
        Boolean p = policy.get(a.uid);
        Policy.Use u = last.get(a.uid);
        String sub = Boolean.TRUE.equals(p) ? (u != null && u.allowed ? "Used " + when(u.time) : "Has access") : Boolean.FALSE.equals(p) ? "Denied" : "No access";
        v.addView(ui.names(a.name, sub, ui.text, Boolean.TRUE.equals(p) ? ui.accent : ui.sub));
        Switch s = new Switch(this);
        s.setChecked(Boolean.TRUE.equals(p));
        s.setClickable(false);
        v.addView(s);
        v.setOnClickListener(x -> {
            boolean on = !allowed(a);
            if (on) policy.set(a.uid, true, 0);
            else policy.forget(a.uid);
            restart(a);
            count();
            adapter.notifyDataSetChanged();
        });
        FrameLayout f = new FrameLayout(this);
        f.addView(v);
        f.setPadding(0, 0, 0, ui.dp(2));
        return f;
    }

    /** An app learns about root when it starts, so a running one is closed. */
    private void restart(App a) {
        new Thread(() -> {
            try {
                Process p = new ProcessBuilder("/system/xbin/su", "-c", "am force-stop " + a.pkg).redirectErrorStream(true).start();
                p.getOutputStream().close();
                p.waitFor();
            } catch (java.io.IOException | InterruptedException e) {
                android.util.Log.w("VosRoot", "force-stop", e);
            }
        }).start();
    }

    static CharSequence when(long seconds) {
        long now = System.currentTimeMillis();
        return now - seconds * 1000 < 60_000 ? "just now" : DateUtils.getRelativeTimeSpanString(seconds * 1000, now, DateUtils.MINUTE_IN_MILLIS).toString();
    }
}
