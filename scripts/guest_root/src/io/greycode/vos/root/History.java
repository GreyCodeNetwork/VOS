package io.greycode.vos.root;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** The last uses of su. */
public class History extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui ui = new Ui(this);
        ui.window();
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.back);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(ui.dp(16), in.getSystemWindowInsetTop(), ui.dp(16), in.getSystemWindowInsetBottom() + ui.dp(20));
            return in;
        });
        LinearLayout list = ui.box(LinearLayout.VERTICAL);
        scroll.addView(list);

        FrameLayout back = new FrameLayout(this);
        View g = ui.glyph(R.drawable.ic_back, ui.text, 24);
        back.addView(g, new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
        back.setBackground(ui.press(ui.shape(ui.card, 24, 24)));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48));
        bp.topMargin = ui.dp(12);
        list.addView(back, bp);
        TextView title = ui.text("History", 32, ui.text);
        title.setPadding(ui.dp(8), ui.dp(18), 0, ui.dp(18));
        list.addView(title);

        List<Policy.Use> uses = new Policy(this).uses();
        int n = Math.min(60, uses.size());
        if (n == 0) {
            TextView none = ui.text("No app has used root yet", 15, ui.sub);
            none.setGravity(Gravity.CENTER);
            none.setPadding(0, ui.dp(80), 0, 0);
            list.addView(none, new LinearLayout.LayoutParams(-1, -2));
        }
        for (int i = 0; i < n; i++) {
            Policy.Use u = uses.get(i);
            LinearLayout v = ui.box(LinearLayout.HORIZONTAL);
            v.setGravity(Gravity.CENTER_VERTICAL);
            v.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
            v.setBackground(ui.shape(ui.card, i == 0 ? 24 : 5, i == n - 1 ? 24 : 5));
            v.addView(ui.icon(ui.appIcon(u.uid), 36));
            LinearLayout names = ui.names(ui.name(u.uid), (u.command.isEmpty() ? "Root shell" : u.command) + "\n" + Main.when(u.time), ui.text, ui.sub);
            ((TextView) names.getChildAt(1)).setMaxLines(3);
            v.addView(names);
            TextView chip = ui.bold(u.allowed ? "Allowed" : "Denied", 12, u.allowed ? ui.onSoft : ui.sub);
            chip.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
            chip.setBackground(ui.shape(u.allowed ? ui.soft : ui.back, 12, 12));
            v.addView(chip);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.bottomMargin = ui.dp(2);
            list.addView(v, p);
        }
        setContentView(scroll);
    }
}
