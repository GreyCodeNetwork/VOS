package io.greycode.vos.root;

import android.app.Activity;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** "Allow this app to use root?" su waits for the answer; without one it is a no for now. */
public class Ask extends Activity {
    private static final int SECONDS = 30;
    private int uid;
    private boolean answered;
    private CountDownTimer timer;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        uid = getIntent().getIntExtra("uid", -1);
        if (uid < 10000) {
            answered = true;
            finish();
            return;
        }
        Ui ui = new Ui(this);
        LinearLayout box = ui.box(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(24), ui.dp(28), ui.dp(24), ui.dp(16));
        box.setBackground(ui.shape(ui.card, 28, 28));
        // No other window may lie over the buttons
        box.setFilterTouchesWhenObscured(true);
        box.addView(ui.icon(ui.appIcon(uid), 56));
        TextView title = ui.text("Allow " + ui.name(uid) + " to use root?", 22, ui.text);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, ui.dp(16), 0, ui.dp(10));
        box.addView(title);
        TextView info = ui.text("It can then read and change everything in this machine. Your phone is not affected.", 14, ui.sub);
        info.setGravity(Gravity.CENTER);
        info.setPadding(0, 0, 0, ui.dp(22));
        box.addView(info);
        LinearLayout two = ui.box(LinearLayout.HORIZONTAL);
        TextView deny = ui.button("Deny", ui.onSoft, ui.soft, v -> answer(false, 0));
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.rightMargin = ui.dp(8);
        two.addView(deny, left);
        two.addView(ui.button("Allow", ui.onAccent, ui.accent, v -> answer(true, 0)), new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(two);
        LinearLayout.LayoutParams once = new LinearLayout.LayoutParams(-1, -2);
        once.topMargin = ui.dp(6);
        box.addView(ui.button("Allow for 10 minutes", ui.accent, ui.card, v -> answer(true, 600)), once);
        setContentView(box, new ViewGroup.LayoutParams(-1, -2));
        getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - ui.dp(32), ui.dp(400)), -2);

        timer = new CountDownTimer(SECONDS * 1000L, 1000) {
            @Override public void onTick(long left) { deny.setText("Deny (" + (left / 1000 + 1) + ")"); }
            @Override public void onFinish() { finish(); }
        }.start();
    }

    private void answer(boolean allow, long seconds) {
        answered = true;
        new Policy(this).set(uid, allow, seconds);
        finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) finish();
    }

    @Override
    protected void onDestroy() {
        if (timer != null) timer.cancel();
        // Closed or timed out: no, but ask again next time
        if (!answered && isFinishing()) new Policy(this).set(uid, false, 5);
        super.onDestroy();
    }
}
