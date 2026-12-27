/* Preloaded into the vold of an Android 10 guest: emulated storage without
 * sdcardfs, next to vold_fuse_shim.c.
 *
 * vold runs /system/bin/sdcard to mount sdcardfs at
 * /mnt/runtime/<view>/emulated, waits up to five seconds for the device
 * number of the "write" view to change, then for sdcard to exit.
 * vine-storage-q.rc has already bound /data/media to the four views, so
 *   - sdcard exits at once with success,
 *   - the device number of a view differs each time vold asks. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdarg.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

EXPORT int stat(const char *path, struct stat *st)
{
    static int (*real)(const char *, struct stat *);
    static dev_t views;
    static const char kViews[] = "/mnt/runtime/";
    if (!real) real = (int (*)(const char *, struct stat *))dlsym(RTLD_NEXT, "stat");
    const int result = real(path, st);
    if (result == 0 && path && !strncmp(path, kViews, sizeof kViews - 1))
        st->st_dev = ++views;
    return result;
}

EXPORT int execl(const char *path, const char *arg0, ...)
{
    if (path && !strcmp(path, "/system/bin/sdcard")) _exit(0);
    const char *argv[64];
    int n = 0;
    va_list ap;
    va_start(ap, arg0);
    for (const char *a = arg0; a && n < 63; a = va_arg(ap, const char *)) argv[n++] = a;
    va_end(ap);
    argv[n] = NULL;
    return execv(path, (char *const *)argv);
}
