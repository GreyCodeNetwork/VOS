package io.greycode.vos.stub;

import android.content.Context;
import android.content.pm.PackageManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class StubConfig {
    final String vmId;
    final String guestPkg;
    final String hostPkg;

    private StubConfig(String vmId, String guestPkg, String hostPkg) {
        this.vmId = vmId;
        this.guestPkg = guestPkg;
        this.hostPkg = hostPkg;
    }

    static StubConfig load(Context context) {
        try (InputStream in = context.getAssets().open("stub.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            JSONObject obj = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            String vmId = obj.optString("vmId", "");
            String guestPkg = obj.optString("guestPkg", "");
            String hostPkg = obj.optString("hostPkg", "io.greycode.vos");
            if (hostPkg.isEmpty()) hostPkg = "io.greycode.vos";
            return new StubConfig(vmId, guestPkg, hostPkg);
        } catch (Throwable ignored) {
            return new StubConfig("", "", "io.greycode.vos");
        }
    }

    static boolean isHostInstalled(Context context, String hostPkg) {
        try {
            context.getPackageManager().getPackageInfo(hostPkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }
}
