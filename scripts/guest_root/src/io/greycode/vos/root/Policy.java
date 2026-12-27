package io.greycode.vos.root;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The answers su reads, one file per app user ID: files/su/policy/&lt;uid&gt; holds "allow" or "deny"
 * and the time it ends in seconds since 1970, 0 for never. su adds a line to files/su/log per use.
 * Apps without an "allow" see no sign of root (scripts/patch_tawcroot_hide.py) unless files/su/shown exists.
 */
final class Policy {
    static final class Use {
        long time;
        int uid;
        boolean allowed;
        String command;
    }

    private final File root;

    Policy(Context c) {
        root = new File(c.getFilesDir(), "su");
        new File(root, "policy").mkdirs();
    }

    void set(int uid, boolean allow, long seconds) {
        try {
            File tmp = new File(root, "policy/" + uid + ".tmp"), f = new File(root, "policy/" + uid);
            long until = seconds == 0 ? 0 : System.currentTimeMillis() / 1000 + seconds;
            Files.write(tmp.toPath(), ((allow ? "allow " : "deny ") + until + "\n").getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    void forget(int uid) { new File(root, "policy/" + uid).delete(); }

    boolean hiding() { return !new File(root, "shown").exists(); }

    void hiding(boolean on) {
        File f = new File(root, "shown");
        try {
            if (on) f.delete();
            else f.createNewFile();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** null: su will ask. */
    Boolean get(int uid) {
        try {
            String[] p = new String(Files.readAllBytes(new File(root, "policy/" + uid).toPath()), StandardCharsets.UTF_8).trim().split(" ");
            long until = Long.parseLong(p[1]);
            return until != 0 && until < System.currentTimeMillis() / 1000 ? null : (Boolean) p[0].equals("allow");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Newest first; the log is cut to its last 200 lines on the way. */
    List<Use> uses() {
        List<Use> r = new ArrayList<>();
        File log = new File(root, "log");
        try {
            List<String> lines = new ArrayList<>();
            for (String l : new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8).split("\n")) if (!l.isEmpty()) lines.add(l);
            if (lines.size() > 400) {
                lines = lines.subList(lines.size() - 200, lines.size());
                Files.write(log.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            for (String l : lines) {
                String[] p = l.split(" ", 4);
                if (p.length < 3) continue;
                Use u = new Use();
                u.time = Long.parseLong(p[0]);
                u.uid = Integer.parseInt(p[1]);
                u.allowed = p[2].equals("allow");
                u.command = p.length > 3 ? p[3] : "";
                r.add(0, u);
            }
        } catch (IOException | NumberFormatException e) {
            // no log yet
        }
        return r;
    }
}
