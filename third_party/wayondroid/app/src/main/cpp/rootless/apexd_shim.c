/* Preloaded into a rootless guest's apexd (Android 14 and later).
 *
 * apexd puts each module's file system image on a loop device and mounts
 * that at /apex/<name>@<version>, then binds it to /apex/<name>. An app has
 * neither loop devices nor mount(2). The engine has already unpacked every
 * module to /apex/<name> (rootless_prep.cpp), so here
 *   - ioctls on the stand-in /dev/loop-control and /dev/block/loopN files
 *     answer as a loop device would,
 *   - the devices' settings below /sys/block/loopN read empty and take any
 *     value,
 *   - mounting a loop device makes <name>@<version> a link to <name>,
 *   - the bind onto <name>, and unmounting, do nothing,
 *   - /proc/mounts and loop/backing_file tell of the modules mounted so far:
 *     Android 17 mounts them all from apexd-bootstrap, and its apexd finds
 *     them there. STATE keeps that, as a file per loop device and per mount.
 * apexd's own checks then read the module's real files. */
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <linux/loop.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

#define STATE "/dev/.vine_apexd/"

static int remember(const char *name, const char *text)
{
    char path[512];
    mkdir("/dev/.vine_apexd", 0755);
    snprintf(path, sizeof path, STATE "%s", name);
    FILE *f = fopen(path, "we");
    if (!f) return -1;
    fputs(text, f);
    return fclose(f);
}

/* -1: not ours, 256: loop-control, else the loop device's number */
static int loop_of(int fd)
{
    char link[40], path[128];
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    const ssize_t n = readlink(link, path, sizeof path - 1);
    if (n <= 0) return -1;
    path[n] = 0;
    int i, end = 0;
    if (!strcmp(path, "/dev/loop-control")) return 256;
    return sscanf(path, "/dev/block/loop%d%n", &i, &end) == 1 && !path[end] ? i : -1;
}

/* apexd mounts from several threads: a number is given out once */
static int free_loop(void)
{
    mkdir("/dev/.vine_apexd", 0755);
    for (int i = 0; i < 256; i++) {
        char path[64];
        snprintf(path, sizeof path, STATE "loop%d", i);
        const int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
        if (fd < 0 && errno == EEXIST) continue;
        if (fd < 0) return -1;
        close(fd);
        return i;
    }
    errno = ENOSPC;
    return -1;
}

static int attach(int loop, int backing)
{
    char link[40], path[300], name[16];
    snprintf(link, sizeof link, "/proc/self/fd/%d", backing);
    const ssize_t n = readlink(link, path, sizeof path - 2);
    if (n <= 0) return -1;
    path[n] = '\n';
    path[n + 1] = 0;
    snprintf(name, sizeof name, "loop%d", loop);
    return remember(name, path);
}

EXPORT int ioctl(int fd, int request, ...)
{
    static int (*real)(int, int, ...);
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    const int loop = loop_of(fd);
    if (loop < 0) {
        if (!real) real = (int (*)(int, int, ...))dlsym(RTLD_NEXT, "ioctl");
        return real(fd, request, arg);
    }
    if (loop == 256) {
        if (request == LOOP_CTL_GET_FREE) return free_loop();
        return request == LOOP_CTL_ADD ? (int)(long)arg : 0;
    }
    if (request == (int)LOOP_GET_STATUS64 || request == (int)LOOP_GET_STATUS) {
        errno = ENXIO; /* free */
        return -1;
    }
    if (request == LOOP_SET_FD) return attach(loop, (int)(long)arg);
    if (request == LOOP_CONFIGURE) return attach(loop, (int)((const struct loop_config *)arg)->fd);
    return 0;
}

/* Android 16's apexd opens them below a sysfs mount of its own */
static const char *settings(const char *path, char out[64])
{
    int loop, end = 0;
    if (!path || (strncmp(path, "/sys/block/loop", 15) && strncmp(path, "block/loop", 10))) return path;
    if (sscanf(strstr(path, "block/loop"), "block/loop%d/loop/backing_file%n", &loop, &end) != 1 || !end) return "/dev/null";
    snprintf(out, 64, STATE "loop%d", loop);
    return out;
}

static FILE *tmpfile_in_memory(void)
{
    const int fd = (int)syscall(__NR_memfd_create, "mounts", 1 /* MFD_CLOEXEC */);
    return fd < 0 ? NULL : fdopen(fd, "w+");
}

static FILE *mounts(FILE *(*real)(const char *, const char *))
{
    FILE *out = tmpfile_in_memory(), *in = real("/proc/mounts", "re");
    char line[1024];
    if (!out) return in;
    while (in && fgets(line, sizeof line, in)) fputs(line, out);
    if (in) fclose(in);
    DIR *d = opendir(STATE);
    for (struct dirent *e; d && (e = readdir(d));) {
        if (!strchr(e->d_name, '@')) continue;
        snprintf(line, sizeof line, STATE "%s", e->d_name);
        if (!(in = real(line, "re"))) continue;
        if (fgets(line, sizeof line, in)) fprintf(out, "%s /apex/%s ext4 ro,nodev,noatime 0 0\n", line, e->d_name);
        fclose(in);
    }
    if (d) closedir(d);
    rewind(out);
    return out;
}

/* std::ifstream opens files with this */
EXPORT FILE *fopen(const char *path, const char *mode)
{
    static FILE *(*real)(const char *, const char *);
    if (!real) real = (FILE *(*)(const char *, const char *))dlsym(RTLD_NEXT, "fopen");
    if (path && !strcmp(path, "/proc/mounts")) return mounts(real);
    return real(path, mode);
}

EXPORT int open(const char *path, int flags, ...)
{
    static int (*real)(const char *, int, ...);
    mode_t mode = 0;
    if ((flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (!real) real = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    char other[64];
    return real(settings(path, other), flags, mode);
}

/* What a fortified open(path, flags) calls */
EXPORT int __open_2(const char *path, int flags)
{
    static int (*real)(const char *, int);
    if (!real) real = (int (*)(const char *, int))dlsym(RTLD_NEXT, "__open_2");
    char other[64];
    return real(settings(path, other), flags);
}

EXPORT int openat(int dir, const char *path, int flags, ...)
{
    static int (*real)(int, const char *, int, ...);
    mode_t mode = 0;
    if ((flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (!real) real = (int (*)(int, const char *, int, ...))dlsym(RTLD_NEXT, "openat");
    char other[64];
    return real(dir, settings(path, other), flags, mode);
}

EXPORT int __openat_2(int dir, const char *path, int flags)
{
    static int (*real)(int, const char *, int);
    if (!real) real = (int (*)(int, const char *, int))dlsym(RTLD_NEXT, "__openat_2");
    char other[64];
    return real(dir, settings(path, other), flags);
}

static int in_apex(const char *path) { return path && !strncmp(path, "/apex/", 6) && path[6]; }

static void forget(const char *target)
{
    char path[512];
    if (!strchr(target, '@') || strchr(target + 6, '/')) return;
    snprintf(path, sizeof path, STATE "%s", target + 6);
    unlink(path);
}

EXPORT int mount(const char *source, const char *target, const char *type, unsigned long flags, const void *data)
{
    static int (*real)(const char *, const char *, const char *, unsigned long, const void *);
    if (in_apex(target)) {
        const char *name = target + 6, *at = strchr(name, '@');
        if (!at || strchr(name, '/')) return 0;
        char module[256], where[256];
        const int len = (int)(at - name);
        struct stat st;
        snprintf(where, sizeof where, "/apex/%.*s", len, name);
        snprintf(module, sizeof module, "%.*s", len, name);
        if (stat(where, &st) != 0) return -1;
        if (rmdir(target) != 0 && errno != ENOENT && errno != ENOTDIR) return -1;
        unlink(target);
        if (symlink(module, target) != 0) return -1;
        return remember(target + 6, source ? source : "none");
    }
    if (!real) real = (int (*)(const char *, const char *, const char *, unsigned long, const void *))dlsym(RTLD_NEXT, "mount");
    return real(source, target, type, flags, data);
}

/* apexd clears the first stage's mount points before the second */
EXPORT int rmdir(const char *path)
{
    static int (*real)(const char *);
    char link[4];
    if (in_apex(path) && strchr(path, '@') && readlink(path, link, sizeof link) >= 0) return unlink(path);
    if (!real) real = (int (*)(const char *))dlsym(RTLD_NEXT, "rmdir");
    return real(path);
}

EXPORT int umount2(const char *target, int flags)
{
    static int (*real)(const char *, int);
    if (in_apex(target)) {
        forget(target);
        return 0;
    }
    if (!real) real = (int (*)(const char *, int))dlsym(RTLD_NEXT, "umount2");
    return real(target, flags);
}
