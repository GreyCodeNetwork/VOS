/*
 * VOS su for Modern (rootless) guests. Built as jniLibs/arm64-v8a/libnbsu.so and copied into
 * the guest by the machine overlay:
 *   /system/xbin/su       mode 04755, only while "Root" is on
 *   /system/bin/nb-runas  mode 0755, VOS's own commands (run as root) switching to a user
 *
 * The guest runs under tawcroot, which emulates users: a set-uid ELF starts with euid 0 inside
 * the guest only. The phone's own user and permissions never change.
 *
 * An app that calls su is asked about by VOS's root manager (scripts/guest_root), which keeps
 * the answers in its files/su/policy; root and the shell user (adb) are not. It is a question of
 * manners, not a wall: tawcroot does not keep the guest's apps out of each other's files.
 *
 * Accepts the usual forms: su, su -c "cmd", su 0 cmd args, su shell -c cmd, su -, su --mount-master.
 */
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <pwd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static int is_number(const char *s) {
    if (!*s) return 0;
    for (; *s; s++) if (!isdigit((unsigned char)*s)) return 0;
    return 1;
}

#define MANAGER "/data/data/io.greycode.vos.root"
#define SU_DIR MANAGER "/files/su"

/* 1 allowed, 0 denied, -1 no (valid) answer */
static int answer_for(uid_t uid) {
    char path[128], buf[64], verdict[8];
    long long until = 0;
    snprintf(path, sizeof path, SU_DIR "/policy/%u", uid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = 0;
    if (sscanf(buf, "%7s %lld", verdict, &until) != 2 || (until && until < (long long)time(NULL))) return -1;
    return !strcmp(verdict, "allow");
}

static void make_dir(const char *path, const struct stat *owner) {
    if (mkdir(path, 0700) == 0 && chown(path, owner->st_uid, owner->st_gid) != 0) { /* still usable */ }
}

static void ask(uid_t uid) {
    pid_t pid = fork();
    if (pid == 0) {
        char id[16];
        snprintf(id, sizeof id, "%u", uid);
        int null = open("/dev/null", O_RDWR);
        if (null >= 0) for (int i = 0; i < 3; i++) dup2(null, i);
        if (setresgid(0, 0, 0) != 0 || setresuid(0, 0, 0) != 0) _exit(1);
        /* NEW_TASK | MULTIPLE_TASK: two apps may ask at once */
        execl("/system/bin/am", "am", "start", "--user", "0", "-f", "0x18000000", "-n", "io.greycode.vos.root/.Ask",
              "--ei", "uid", id, (char *)NULL);
        _exit(127);
    }
    if (pid > 0) waitpid(pid, NULL, 0);
}

/* May this app user have root? Asks once for calls that come together, and writes the log. */
static int allowed(uid_t uid, const char *what) {
    struct stat owner;
    if (stat(MANAGER, &owner) != 0) return 1; /* no manager in this machine */
    if (owner.st_uid == uid) return 1; /* it closes apps whose answer changed */
    make_dir(MANAGER "/files", &owner);
    make_dir(SU_DIR, &owner);
    make_dir(SU_DIR "/policy", &owner);
    int ok = answer_for(uid);
    if (ok < 0) {
        char req[128];
        struct stat st;
        snprintf(req, sizeof req, SU_DIR "/asking-%u", uid);
        if (stat(req, &st) == 0 && time(NULL) - st.st_mtime > 40) unlink(req);
        int fd = open(req, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (fd >= 0) {
            close(fd);
            ask(uid);
        }
        for (int i = 0; i < 350 && (ok = answer_for(uid)) < 0; i++) usleep(100000);
        if (fd >= 0) unlink(req);
    }
    int log = open(SU_DIR "/log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (log >= 0) {
        char line[256];
        if (fchown(log, owner.st_uid, owner.st_gid) != 0) { /* still readable */ }
        int n = snprintf(line, sizeof line - 1, "%lld %u %s %.180s", (long long)time(NULL), uid, ok > 0 ? "allow" : "deny", what);
        if (n > (int)sizeof line - 2) n = (int)sizeof line - 2;
        for (int i = 0; i < n; i++) if (line[i] == '\n' || line[i] == '\r') line[i] = ' ';
        line[n++] = '\n';
        if (write(log, line, (size_t)n) < 0) { /* only the log */ }
        close(log);
    }
    return ok > 0;
}

int main(int argc, char **argv) {
    uid_t uid = 0;
    const char *cmd = NULL;
    const char *shell = "/system/bin/sh";
    int login = 0, i = 1, have_user = 0;
    for (; i < argc; i++) {
        const char *a = argv[i];
        if (!strcmp(a, "-c") || !strcmp(a, "--command")) {
            if (i + 1 < argc) cmd = argv[++i];
        } else if (!strncmp(a, "--command=", 10)) {
            cmd = a + 10;
        } else if (!strcmp(a, "-") || !strcmp(a, "-l") || !strcmp(a, "--login")) {
            login = 1;
        } else if (!strcmp(a, "-s") || !strcmp(a, "--shell")) {
            if (i + 1 < argc) shell = argv[++i];
        } else if (!strcmp(a, "-v") || !strcmp(a, "--version")) {
            puts("2.0:VOS");
            return 0;
        } else if (!strcmp(a, "-V")) {
            puts("2");
            return 0;
        } else if (!strcmp(a, "-h") || !strcmp(a, "--help")) {
            puts("usage: su [-c CMD] [-] [USER|UID [COMMAND ARGS...]]");
            return 0;
        } else if (a[0] == '-' && a[1]) {
            /* -mm, --mount-master, -p, --preserve-environment, -Z ...: nothing to do here */
        } else if (!have_user) {
            have_user = 1;
            if (is_number(a)) {
                uid = (uid_t)strtoul(a, NULL, 10);
            } else {
                struct passwd *pw = getpwnam(a);
                if (!pw) {
                    fprintf(stderr, "su: unknown user %s\n", a);
                    return 1;
                }
                uid = pw->pw_uid;
            }
        } else {
            break; /* the rest is the command */
        }
    }
    if (getuid() >= 10000 && !allowed(getuid(), cmd ? cmd : i < argc ? argv[i] : "")) {
        fprintf(stderr, "Permission denied\n");
        return 13;
    }
    gid_t gid = (gid_t)uid;
    if (setgroups(0, NULL) != 0 && uid != getuid()) { /* not fatal for root -> root */ }
    if (setresgid(gid, gid, gid) != 0 || setresuid(uid, uid, uid) != 0) {
        fprintf(stderr, "su: permission denied\n");
        return 1;
    }
    if (uid == 0) {
        setenv("HOME", "/data", 1);
        setenv("USER", "root", 1);
        setenv("LOGNAME", "root", 1);
    }
    setenv("SHELL", shell, 1);
    if (cmd) {
        execl(shell, "sh", "-c", cmd, (char *)NULL);
    } else if (i < argc) {
        execvp(argv[i], argv + i);
    } else {
        execl(shell, login ? "-sh" : "sh", (char *)NULL);
    }
    fprintf(stderr, "su: %s\n", strerror(errno));
    return 127;
}
