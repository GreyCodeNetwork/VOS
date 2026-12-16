package app.nestbox.guest;

import android.content.ClipData;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight guest clipboard daemon running under app_process.
 * Bridges guest IClipboard <-> host HwBridgeServer over abstract Unix socket `ro.nestbox.hw_socket`.
 */
public final class NestboxClip {
    private static final int MAGIC = 0x4E424857; // "NBHW"
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 20;
    private static final int MAX_FRAME = 1024 * 1024;
    private static final int MAX_CLIP_CHARS = 256 * 1024;

    private static final int CH_SYSTEM = 0;
    private static final int OP_SYS_HELLO = 1;
    private static final int OP_SYS_CONFIG = 2;
    private static final int OP_SYS_CLIPBOARD = 4;

    private static final String SHELL_PKG = "com.android.shell";
    private static final String LISTENER_IFACE = "android.content.IOnPrimaryClipChangedListener";

    private volatile boolean syncEnabled = true;
    private volatile String lastText = null;
    private volatile OutputStream bridgeOut = null;
    private final Object writeLock = new Object();
    private int nextSeq = 1;

    private Object clipboardService;
    private Method getClipMethod;
    private Method setClipMethod;
    private Method addListenerMethod;
    private Object listenerProxy;
    private Binder listenerBinder;

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
        }
        new NestboxClip().run();
    }

    private void run() {
        String socketName = getProp("ro.nestbox.hw_socket");
        if (socketName == null || socketName.isEmpty()) {
            socketName = "nestbox-hw-" + getProp("ro.nestbox.vm_id");
        }
        if (socketName.equals("nestbox-hw-")) {
            System.err.println("nestbox-clip: ro.nestbox.hw_socket not set");
            return;
        }

        final String targetSocket = socketName;
        Thread bridgeThread = new Thread(() -> bridgeLoop(targetSocket), "nb-clip-bridge");
        bridgeThread.setDaemon(false);
        bridgeThread.start();

        attachClipboardLoop();
        Looper.loop();
    }

    private void attachClipboardLoop() {
        while (true) {
            try {
                if (ensureClipboard()) {
                    return;
                }
            } catch (Throwable t) {
                System.err.println("nestbox-clip: attach failed: " + t);
            }
            sleepMs(1000);
        }
    }

    private synchronized boolean ensureClipboard() throws Exception {
        if (clipboardService != null) return true;
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "clipboard");
        if (binder == null) return false;
        Class<?> stub = Class.forName("android.content.IClipboard$Stub");
        Object svc = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        Class<?> listenerIface = Class.forName(LISTENER_IFACE);

        getClipMethod = svc.getClass().getMethod("getPrimaryClip", String.class, String.class, int.class);
        setClipMethod = svc.getClass().getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class);
        addListenerMethod = svc.getClass().getMethod("addPrimaryClipChangedListener", listenerIface, String.class, String.class, int.class);

        listenerBinder = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == FIRST_CALL_TRANSACTION) {
                    data.enforceInterface(LISTENER_IFACE);
                    onGuestClipboardChanged();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
        listenerProxy = Proxy.newProxyInstance(
            listenerIface.getClassLoader(),
            new Class<?>[]{listenerIface},
            (p, m, a) -> "asBinder".equals(m.getName()) ? listenerBinder : null
        );
        addListenerMethod.invoke(svc, listenerProxy, SHELL_PKG, null, 0);
        clipboardService = svc;
        System.err.println("nestbox-clip: attached to guest IClipboard");
        return true;
    }

    private void resetClipboard() {
        synchronized (this) {
            clipboardService = null;
        }
    }

    private void onGuestClipboardChanged() {
        if (!syncEnabled) return;
        String text = readGuestClipboard();
        if (text == null || text.isEmpty()) return;
        if (text.length() > MAX_CLIP_CHARS) text = text.substring(0, MAX_CLIP_CHARS);
        if (text.equals(lastText)) return;
        lastText = text;
        sendClipboardToHost(text);
    }

    private String readGuestClipboard() {
        try {
            if (!ensureClipboard()) return null;
            ClipData cd = (ClipData) getClipMethod.invoke(clipboardService, SHELL_PKG, null, 0);
            if (cd == null || cd.getItemCount() == 0) return null;
            ClipData.Item item = cd.getItemAt(0);
            CharSequence cs = item.getText();
            if (cs != null) return cs.toString();
            String html = item.getHtmlText();
            if (html != null) return html;
            return item.getUri() != null ? item.getUri().toString() : null;
        } catch (Throwable t) {
            resetClipboard();
            return null;
        }
    }

    private void writeGuestClipboard(String text) {
        try {
            if (!ensureClipboard()) return;
            String clipped = text.length() > MAX_CLIP_CHARS ? text.substring(0, MAX_CLIP_CHARS) : text;
            setClipMethod.invoke(clipboardService, ClipData.newPlainText("nestbox", clipped), SHELL_PKG, null, 0);
        } catch (Throwable t) {
            resetClipboard();
        }
    }

    private void bridgeLoop(String socketName) {
        while (true) {
            LocalSocket sock = null;
            try {
                sock = new LocalSocket(LocalSocket.SOCKET_STREAM);
                sock.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
                OutputStream out = sock.getOutputStream();
                InputStream in = sock.getInputStream();
                bridgeOut = out;

                sendFrame(out, CH_SYSTEM, OP_SYS_HELLO, 0, "{\"role\":\"clipboard\"}");
                System.err.println("nestbox-clip: connected to " + socketName);

                while (true) {
                    Frame f = readFrame(in);
                    if (f == null) break;
                    handleHostFrame(f);
                }
            } catch (Throwable ignored) {
            } finally {
                bridgeOut = null;
                if (sock != null) {
                    try { sock.close(); } catch (IOException ignored) {}
                }
            }
            sleepMs(1500);
        }
    }

    private void handleHostFrame(Frame f) {
        if (f.channel != CH_SYSTEM) return;
        if (f.op == OP_SYS_HELLO || f.op == OP_SYS_CONFIG) {
            Boolean cfg = jsonBool(f.text, "clipboardSync");
            if (cfg != null) syncEnabled = cfg;
        } else if (f.op == OP_SYS_CLIPBOARD) {
            Boolean enabledField = jsonBool(f.text, "enabled");
            if (enabledField != null && !enabledField) return;
            if (!syncEnabled) return;
            String text = jsonString(f.text, "text");
            if (text == null || text.isEmpty() || text.equals(lastText)) return;
            lastText = text;
            writeGuestClipboard(text);
        }
    }

    private void sendClipboardToHost(String text) {
        OutputStream out = bridgeOut;
        if (out == null) return;
        try {
            String json = "{\"text\":\"" + escapeJson(text) + "\"}";
            sendFrame(out, CH_SYSTEM, OP_SYS_CLIPBOARD, 0, json);
        } catch (IOException ignored) {
        }
    }

    private void sendFrame(OutputStream out, int channel, int op, int flags, String json) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            ByteBuffer bb = ByteBuffer.allocate(HEADER_BYTES + payload.length).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(MAGIC);
            bb.putShort((short) VERSION);
            bb.putShort((short) channel);
            bb.putShort((short) op);
            bb.putShort((short) flags);
            bb.putInt(nextSeq++);
            bb.putInt(payload.length);
            bb.put(payload);
            out.write(bb.array());
            out.flush();
        }
    }

    private static final class Frame {
        final int channel;
        final int op;
        final String text;

        Frame(int channel, int op, String text) {
            this.channel = channel;
            this.op = op;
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
        bb.getShort(); // flags
        bb.getInt(); // seq
        int len = bb.getInt();
        if (magic != MAGIC || version != VERSION || len < 0 || len > MAX_FRAME) {
            return null;
        }
        byte[] payload = len > 0 ? readExact(in, len) : new byte[0];
        if (payload == null) return null;
        return new Frame(channel, op, new String(payload, StandardCharsets.UTF_8));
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
        } catch (InterruptedException ignored) {
        }
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Boolean jsonBool(String json, String key) {
        int valStart = findJsonValueStart(json, key);
        if (valStart < 0) return null;
        if (json.startsWith("true", valStart)) return Boolean.TRUE;
        if (json.startsWith("false", valStart)) return Boolean.FALSE;
        return null;
    }

    private static String jsonString(String json, String key) {
        int valStart = findJsonValueStart(json, key);
        if (valStart < 0 || valStart >= json.length() || json.charAt(valStart) != '"') return null;
        StringBuilder sb = new StringBuilder();
        for (int i = valStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') return sb.toString();
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                            i += 4;
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static int findJsonValueStart(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = 0;
        while (idx < json.length()) {
            int pos = json.indexOf(needle, idx);
            if (pos < 0) return -1;
            // Ensure key is not inside a string value by checking preceding non-whitespace is '{' or ','
            int prev = pos - 1;
            while (prev >= 0 && Character.isWhitespace(json.charAt(prev))) prev--;
            if (prev < 0 || (json.charAt(prev) != '{' && json.charAt(prev) != ',')) {
                idx = pos + needle.length();
                continue;
            }
            int colon = pos + needle.length();
            while (colon < json.length() && Character.isWhitespace(json.charAt(colon))) colon++;
            if (colon < json.length() && json.charAt(colon) == ':') {
                int val = colon + 1;
                while (val < json.length() && Character.isWhitespace(json.charAt(val))) val++;
                return val;
            }
            idx = pos + needle.length();
        }
        return -1;
    }
}
