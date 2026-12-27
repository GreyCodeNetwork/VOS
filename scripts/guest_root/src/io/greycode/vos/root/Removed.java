package io.greycode.vos.root;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** An uninstalled app's answer goes with it: Android may give its user ID to another app. */
public class Removed extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        int uid = i.getIntExtra(Intent.EXTRA_UID, -1);
        if (Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(i.getAction()) && uid >= 10000) new Policy(c).forget(uid);
    }
}
