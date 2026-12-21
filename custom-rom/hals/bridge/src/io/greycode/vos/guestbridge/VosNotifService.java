package io.greycode.vos.guestbridge;

import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Guest-side bridge service installed in /system/app/VosBridge/VosBridge.apk.
 * Connects to host HwBridgeServer over abstract socket `ro.vos.hw_socket` using NBHW v1 framing:
 *   - Forwards posted/removed notifications for host-allowlisted packages (OP_SYS_NOTIF)
 *   - Serves installed launcher apps, PNG icons, and app launches (OP_SYS_APPS)
 */
public final class VosNotifService extends NotificationListenerService {
    private static final String TAG = "VosBridge";

    private static final int MAGIC = 0x4E424857; // "NBHW"
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 20;
    private static final int MAX_FRAME = 16 * 1024 * 1024;

    private static final int FLAG_REPLY = 1 << 0;
    private static final int FLAG_ERROR = 1 << 1;
    private static final int FLAG_PUSH = 1 << 2;

    private static final int CH_SYSTEM = 0;
    private static final int OP_SYS_HELLO = 1;
    private static final int OP_SYS_CONFIG = 2;
    private static final int OP_SYS_NOTIF = 5;
    private static final int OP_SYS_APPS = 6;

    private static final int LAUNCHER_ICON_PX = 192;
    private static final int NOTIF_ICON_PX = 96;

    private final Object writeLock = new Object();
    private final Set<String> forwardedKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, String> appLabelCache = new ConcurrentHashMap<>();
    private final Map<String, String> notifIconCache = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    private volatile boolean running = false;
    private volatile boolean notifForwarding = true;
    private volatile Set<String> allowedApps = Collections.emptySet();
    private volatile OutputStream bridgeOut = null;
    private volatile LocalSocket activeSocket = null;
    private Thread bridgeThread = null;
    private int nextSeq = 1;
    private boolean pkgReceiverRegistered = false;
    private final BroadcastReceiver pkgReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
            if (intent.getData() == null) return;
            String pkg = intent.getData().getSchemeSpecificPart();
            if (pkg == null || pkg.isEmpty()) return;
            appLabelCache.remove(pkg);
            notifIconCache.remove(pkg);
            try {
                JSONObject payload = new JSONObject();
                payload.put("event", "package_removed");
                payload.put("pkg", pkg);
                sendPush(OP_SYS_APPS, payload.toString());
            } catch (Throwable ignored) {}
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        registerPkgReceiver();
        startBridge();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        registerPkgReceiver();
        startBridge();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (pkgReceiverRegistered) {
            try { unregisterReceiver(pkgReceiver); } catch (Throwable ignored) {}
            pkgReceiverRegistered = false;
        }
        closeSocket();
        workers.shutdownNow();
        super.onDestroy();
    }

    private synchronized void registerPkgReceiver() {
        if (pkgReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
            filter.addDataScheme("package");
            registerReceiver(pkgReceiver, filter);
            pkgReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "registerPkgReceiver failed: " + t.getMessage());
        }
    }

    private synchronized void startBridge() {
        if (running) return;
        final String socketName = resolveSocketName();
        if (socketName == null || socketName.isEmpty()) {
            Log.w(TAG, "ro.vos.hw_socket not set; waiting");
            return;
        }
        running = true;
        bridgeThread = new Thread(() -> bridgeLoop(socketName), "vos-bridge");
        bridgeThread.setDaemon(true);
        bridgeThread.start();
    }

    private static String resolveSocketName() {
        String s = getProp("ro.vos.hw_socket");
        if (s != null && !s.isEmpty()) return s;
        String vmId = getProp("ro.vos.vm_id");
        if (vmId != null && !vmId.isEmpty()) return "vos-hw-" + vmId;
        return null;
    }

    private void closeSocket() {
        bridgeOut = null;
        LocalSocket sock = activeSocket;
        activeSocket = null;
        if (sock != null) {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void bridgeLoop(String socketName) {
        while (running) {
            LocalSocket sock = null;
            try {
                sock = new LocalSocket(LocalSocket.SOCKET_STREAM);
                sock.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
                activeSocket = sock;
                OutputStream out = sock.getOutputStream();
                InputStream in = sock.getInputStream();
                bridgeOut = out;

                sendFrame(out, CH_SYSTEM, OP_SYS_HELLO, 0, nextSeq++, "{\"role\":\"bridge\"}");
                Log.i(TAG, "connected to " + socketName);

                while (running) {
                    Frame f = readFrame(in);
                    if (f == null) break;
                    handleHostFrame(f);
                }
            } catch (Throwable t) {
                if (running) Log.d(TAG, "bridge reconnect: " + t.getMessage());
            } finally {
                closeSocket();
                if (sock != null) {
                    try { sock.close(); } catch (IOException ignored) {}
                }
            }
            if (running) sleepMs(1500);
        }
    }

    private void handleHostFrame(final Frame f) {
        if (f.channel != CH_SYSTEM) return;
        if (f.op == OP_SYS_HELLO || f.op == OP_SYS_CONFIG) {
            applyConfig(f.text);
        } else if (f.op == OP_SYS_APPS && (f.flags & FLAG_REPLY) == 0) {
            workers.execute(() -> handleAppsRequest(f));
        }
    }

    private void applyConfig(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            if (obj.has("notifForwarding")) {
                notifForwarding = obj.optBoolean("notifForwarding", true);
            }
            if (obj.has("notifApps")) {
                JSONArray arr = obj.optJSONArray("notifApps");
                Set<String> next = new HashSet<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String pkg = arr.optString(i, "");
                        if (!pkg.isEmpty()) next.add(pkg);
                    }
                }
                allowedApps = Collections.unmodifiableSet(next);
            }
        } catch (Throwable t) {
            Log.w(TAG, "bad config: " + t.getMessage());
        }
    }

    private void handleAppsRequest(Frame req) {
        try {
            JSONObject obj = req.text.isEmpty() ? new JSONObject() : new JSONObject(req.text);
            String cmd = obj.optString("cmd", "list");
            JSONObject reply;
            switch (cmd) {
                case "list":
                    reply = buildAppsListJson();
                    break;
                case "icon":
                    reply = buildIconJson(obj.optString("pkg", ""));
                    break;
                case "launch":
                    reply = launchApp(obj.optString("pkg", ""));
                    break;
                default:
                    reply = new JSONObject().put("error", "unknown cmd: " + cmd);
                    sendReply(req.seq, FLAG_REPLY | FLAG_ERROR, reply.toString());
                    return;
            }
            sendReply(req.seq, FLAG_REPLY, reply.toString());
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            sendReply(req.seq, FLAG_REPLY | FLAG_ERROR, "{\"error\":" + JSONObject.quote(msg) + "}");
        }
    }

    private JSONObject buildAppsListJson() throws Exception {
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(intent, 0);
        Map<String, JSONObject> byPkg = new LinkedHashMap<>();
        String selfPkg = getPackageName();
        for (ResolveInfo ri : resolved) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg) || byPkg.containsKey(pkg)) continue;
            CharSequence labelCs = ri.loadLabel(pm);
            String label = labelCs != null ? labelCs.toString().trim() : pkg;
            if (label.isEmpty()) label = pkg;
            appLabelCache.put(pkg, label);
            int flags = ri.activityInfo.applicationInfo != null ? ri.activityInfo.applicationInfo.flags : 0;
            boolean isSystem = (flags & ApplicationInfo.FLAG_SYSTEM) != 0
                && (flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            JSONObject item = new JSONObject();
            item.put("pkg", pkg);
            item.put("label", label);
            item.put("isSystem", isSystem);
            byPkg.put(pkg, item);
        }
        List<JSONObject> list = new ArrayList<>(byPkg.values());
        Collections.sort(list, Comparator.comparing(o -> o.optString("label", "").toLowerCase()));
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return new JSONObject().put("apps", arr);
    }

    private JSONObject buildIconJson(String pkg) throws Exception {
        if (pkg.isEmpty()) throw new IllegalArgumentException("missing pkg");
        String b64 = renderIconBase64(pkg, LAUNCHER_ICON_PX);
        return new JSONObject().put("pkg", pkg).put("iconPng", b64 != null ? b64 : "");
    }

    private JSONObject launchApp(String pkg) throws Exception {
        if (pkg.isEmpty()) return new JSONObject().put("ok", false).put("error", "missing pkg");
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            return new JSONObject().put("ok", false).put("error", "no launcher activity for " + pkg);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        startActivity(launch);
        return new JSONObject().put("ok", true);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (!notifForwarding || sbn == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.isEmpty() || pkg.equals(getPackageName())) return;
        if (!allowedApps.contains(pkg)) return;

        Notification n = sbn.getNotification();
        if (n == null) return;
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        Bundle extras = n.extras != null ? n.extras : Bundle.EMPTY;
        String title = safeText(extras.getCharSequence(Notification.EXTRA_TITLE));
        if (title.isEmpty()) title = safeText(extras.getCharSequence(Notification.EXTRA_TITLE_BIG));
        String text = safeText(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (text.isEmpty()) text = safeText(extras.getCharSequence(Notification.EXTRA_TEXT));
        if (text.isEmpty()) text = safeText(n.tickerText);
        String subText = safeText(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        if (title.isEmpty() && text.isEmpty()) return;

        String key = sbn.getKey() != null ? sbn.getKey() : (pkg + ":" + sbn.getId());
        forwardedKeys.add(key);

        String appName = resolveAppName(pkg);
        long whenMs = n.when > 0 ? n.when : sbn.getPostTime();
        boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        String iconPng = cachedNotifIcon(pkg);

        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "post");
            payload.put("key", key);
            payload.put("pkg", pkg);
            payload.put("appName", appName);
            payload.put("id", sbn.getId());
            payload.put("tag", sbn.getTag() != null ? sbn.getTag() : "");
            payload.put("title", title.isEmpty() ? appName : title);
            payload.put("text", text);
            payload.put("subText", subText);
            payload.put("whenMs", whenMs);
            payload.put("ongoing", ongoing);
            if (iconPng != null && !iconPng.isEmpty()) payload.put("iconPng", iconPng);
            sendPush(OP_SYS_NOTIF, payload.toString());
        } catch (Throwable t) {
            Log.w(TAG, "post notif failed: " + t.getMessage());
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey() != null ? sbn.getKey() : (sbn.getPackageName() + ":" + sbn.getId());
        if (!forwardedKeys.remove(key)) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "remove");
            payload.put("key", key);
            payload.put("pkg", sbn.getPackageName() != null ? sbn.getPackageName() : "");
            payload.put("id", sbn.getId());
            payload.put("tag", sbn.getTag() != null ? sbn.getTag() : "");
            sendPush(OP_SYS_NOTIF, payload.toString());
        } catch (Throwable ignored) {
        }
    }

    private String resolveAppName(String pkg) {
        String cached = appLabelCache.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            String label = pm.getApplicationLabel(ai).toString();
            if (!label.isEmpty()) {
                appLabelCache.put(pkg, label);
                return label;
            }
        } catch (Throwable ignored) {}
        return pkg;
    }

    private String cachedNotifIcon(String pkg) {
        String cached = notifIconCache.get(pkg);
        if (cached != null) return cached;
        String rendered = renderIconBase64(pkg, NOTIF_ICON_PX);
        if (rendered != null) {
            if (notifIconCache.size() > 64) notifIconCache.clear();
            notifIconCache.put(pkg, rendered);
        }
        return rendered;
    }

    private String renderIconBase64(String pkg, int sizePx) {
        try {
            PackageManager pm = getPackageManager();
            Drawable d = null;
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch != null) {
                ResolveInfo ri = pm.resolveActivity(launch, 0);
                if (ri != null) d = ri.loadIcon(pm);
            }
            if (d == null) d = pm.getApplicationIcon(pkg);
            if (d == null) return null;
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(c);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            bmp.compress(Bitmap.CompressFormat.PNG, 92, baos);
            bmp.recycle();
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String safeText(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private void sendPush(int op, String json) {
        OutputStream out = bridgeOut;
        if (out == null) return;
        try {
            sendFrame(out, CH_SYSTEM, op, FLAG_PUSH, 0, json);
        } catch (IOException ignored) {}
    }

    private void sendReply(int seq, int flags, String json) {
        OutputStream out = bridgeOut;
        if (out == null) return;
        try {
            sendFrame(out, CH_SYSTEM, OP_SYS_APPS, flags, seq, json);
        } catch (IOException ignored) {}
    }

    private void sendFrame(OutputStream out, int channel, int op, int flags, int seq, String json) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            ByteBuffer bb = ByteBuffer.allocate(HEADER_BYTES + payload.length).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(MAGIC);
            bb.putShort((short) VERSION);
            bb.putShort((short) channel);
            bb.putShort((short) op);
            bb.putShort((short) flags);
            bb.putInt(seq);
            bb.putInt(payload.length);
            bb.put(payload);
            out.write(bb.array());
            out.flush();
        }
    }

    private static final class Frame {
        final int channel;
        final int op;
        final int flags;
        final int seq;
        final String text;

        Frame(int channel, int op, int flags, int seq, String text) {
            this.channel = channel;
            this.op = op;
            this.flags = flags;
            this.seq = seq;
            this.text = text;
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        byte[] hdr = readExact(in, HEADER_BYTES);
        if (hdr == null) return null;
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt();
        int version = bb.getShort() & 0xFFFF;
        int channel = bb.getShort() & 0xFFFF;
        int op = bb.getShort() & 0xFFFF;
        int flags = bb.getShort() & 0xFFFF;
        int seq = bb.getInt();
        int len = bb.getInt();
        if (magic != MAGIC || version != VERSION || len < 0 || len > MAX_FRAME) return null;
        byte[] payload = len > 0 ? readExact(in, len) : new byte[0];
        if (payload == null) return null;
        return new Frame(channel, op, flags, seq, new String(payload, StandardCharsets.UTF_8));
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n;
            try {
                n = in.read(buf, off, len - off);
            } catch (EOFException e) {
                return null;
            }
            if (n < 0) return null;
            off += n;
        }
        return buf;
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return (String) sp.getMethod("get", String.class, String.class).invoke(null, key, "");
        } catch (Throwable t) {
            return "";
        }
    }

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {}
    }
}
