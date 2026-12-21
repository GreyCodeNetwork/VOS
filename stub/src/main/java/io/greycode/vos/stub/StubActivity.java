package io.greycode.vos.stub;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Trampoline launcher activity for a VM guest app installed as a dynamic mini stub APK.
 * Launches the host NestBox activity into the target VM + guest package, or prompts
 * self-uninstall if NestBox has been uninstalled from the host device.
 */
public final class StubActivity extends Activity {
    private static final String EXTRA_OPEN_VM = "openVm";
    private static final String EXTRA_LAUNCH_PKG = "launchPkg";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        StubConfig cfg = StubConfig.load(this);
        if (!StubConfig.isHostInstalled(this, cfg.hostPkg)) {
            promptSelfUninstall();
            finish();
            return;
        }
        try {
            Intent launch = new Intent(Intent.ACTION_VIEW)
                .setClassName(cfg.hostPkg, cfg.hostPkg + ".MainActivity")
                .putExtra(EXTRA_OPEN_VM, cfg.vmId)
                .putExtra(EXTRA_LAUNCH_PKG, cfg.guestPkg)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK |
                        Intent.FLAG_ACTIVITY_CLEAR_TOP |
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                );
            startActivity(launch);
        } catch (Throwable ignored) {
            // Host activity unavailable; offer clean self-removal rather than silent failure.
            if (!StubConfig.isHostInstalled(this, cfg.hostPkg)) {
                promptSelfUninstall();
            }
        }
        finish();
    }

    private void promptSelfUninstall() {
        try {
            Intent del = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(del);
        } catch (Throwable ignored) {
        }
    }
}
