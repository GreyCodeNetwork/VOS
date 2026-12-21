package io.greycode.vos.stub;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/**
 * Watches for complete uninstallation of the host NestBox app and requests removal of this stub.
 */
public final class HostWatchReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(intent.getAction())) return;
        Uri data = intent.getData();
        String removedPkg = data != null ? data.getSchemeSpecificPart() : null;
        if (removedPkg == null || removedPkg.isEmpty()) return;

        StubConfig cfg = StubConfig.load(context);
        if (!cfg.hostPkg.equals(removedPkg)) return;
        if (StubConfig.isHostInstalled(context, cfg.hostPkg)) return;

        UninstallStatusReceiver.requestSelfUninstall(context);
    }
}
