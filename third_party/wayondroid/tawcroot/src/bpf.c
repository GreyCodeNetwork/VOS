/* bpf(2) maps for `--init` sessions.
 *
 * From Android 14 on, system_server's ConnectivityService keeps the
 * firewall, permission and traffic tables in BPF maps pinned below
 * /sys/fs/bpf and does not start without them. No app may load BPF. Nothing
 * here runs the programs that would act on those tables, so a map only has
 * to remember what was written: it is a file (include/bpf.h), and a map fd
 * is an ordinary descriptor of it.
 *
 * Loading and attaching programs and making new maps stay EPERM, as for any
 * unprivileged process. */
#include <stdint.h>
#include <fcntl.h>
#include <asm/unistd.h>
#include <linux/bpf.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include "bpf.h"
#include "dispatch.h"
#include "errno_neg.h"
#include "fdtab.h"
#include "io.h"
#include "namespace.h"
#include "path.h"
#include "path_scratch.h"
#include "raw_sys.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "usercopy.h"

#define MAX_KEY 256
#define MAX_VALUE 1024

struct view {
    struct tawc_bpf_map *m;
    size_t len;
    int fd;             /* holds the lock */
    int writable;
};

static size_t pad8(size_t n) { return (n + 7) & ~(size_t)7; }

static int is_array(const struct tawc_bpf_map *m)
{
    return m->type == BPF_MAP_TYPE_ARRAY || m->type == BPF_MAP_TYPE_DEVMAP;
}

static size_t stride(const struct tawc_bpf_map *m)
{
    return is_array(m) ? pad8(m->value_size) : 8 + pad8(m->key_size) + pad8(m->value_size);
}

static unsigned char *slot(const struct view *v, uint32_t i)
{
    return (unsigned char *)(v->m + 1) + (size_t)i * stride(v->m);
}

/* The header behind guest fd `fd`, or TAWC_EINVAL when it is not a map. */
static long header(int fd, struct tawc_bpf_map *h)
{
    if (tawcroot_fd_is_reserved(fd)) return TAWC_EBADF;
    struct stat st;
    long e = TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0);
    if (e < 0) return e;
    if (!S_ISREG(st.st_mode)) return TAWC_EINVAL;
    e = TAWC_RAW(TAWC_SYS_pread64, fd, (long)h, sizeof *h, 0, 0, 0);
    if (e == (long)sizeof *h && h->magic == TAWC_BPF_MAGIC && h->type == BPF_MAP_TYPE_RINGBUF)
        return (size_t)st.st_size < 2 * (size_t)h->max_entries ? TAWC_EINVAL : 0;
    if (e != (long)sizeof *h || h->magic != TAWC_BPF_MAGIC || !h->key_size || h->key_size > MAX_KEY ||
        !h->value_size || h->value_size > MAX_VALUE || h->max_entries > 1u << 20)
        return TAWC_EINVAL;
    return (size_t)st.st_size < sizeof *h + (size_t)h->max_entries * stride(h) ? TAWC_EINVAL : 0;
}

static void view_close(struct view *v)
{
    tawc_munmap(v->m, v->len);
    tawc_close(v->fd);
}

/* Maps and locks the file through a descriptor of its own: flock is per
 * open file, and threads share the guest's. */
static long view_open(int fd, int write, struct view *v)
{
    struct tawc_bpf_map h;
    long e = header(fd, &h);
    if (e < 0) return e;
    if (h.type == BPF_MAP_TYPE_RINGBUF) return TAWC_EINVAL;
    long mode = tawc_fcntl(fd, F_GETFL, 0);
    if (mode < 0) return mode;
    if (write ? (mode & O_ACCMODE) == O_RDONLY : (mode & O_ACCMODE) == O_WRONLY) return TAWC_EPERM;
    char path[40];
    size_t n = 0;
    if (tawc_str_append(path, sizeof path, &n, "/proc/self/fd/") ||
        tawc_str_append_dec(path, sizeof path, &n, (unsigned long)fd)) return TAWC_EINVAL;
    long own = tawc_openat(AT_FDCWD, path, O_RDWR | O_CLOEXEC, 0);
    if (own < 0) return own;
    e = TAWC_RAW(__NR_flock, own, write ? 2 /*LOCK_EX*/ : 1 /*LOCK_SH*/, 0, 0, 0, 0);
    if (e < 0) { tawc_close((int)own); return e; }
    v->fd = (int)own;
    v->len = sizeof h + (size_t)h.max_entries * stride(&h);
    v->writable = write;
    long p = tawc_mmap(0, v->len, PROT_READ | (write ? PROT_WRITE : 0), MAP_SHARED, (int)own, 0);
    if (p < 0 && p >= -4095) { tawc_close((int)own); return p; }
    v->m = (struct tawc_bpf_map *)p;
    return 0;
}

/* Slot of `key` in a hash, or -1; `spare` gets the first unused one. */
static long find(const struct view *v, const unsigned char *key, long *spare)
{
    if (spare) *spare = v->m->slots < v->m->max_entries ? (long)v->m->slots : -1;
    long unused = -1;
    for (uint32_t i = 0; i < v->m->slots && i < v->m->max_entries; ++i) {
        const unsigned char *s = slot(v, i);
        if (!*(const uint32_t *)s) {
            if (unused < 0) unused = (long)i;
        } else if (!memcmp(s + 8, key, v->m->key_size)) {
            return (long)i;
        }
    }
    if (spare && unused >= 0) *spare = unused;
    return -1;
}

static long lookup(const struct view *v, const unsigned char *key, void *out)
{
    const struct tawc_bpf_map *m = v->m;
    const unsigned char *value;
    if (is_array(m)) {
        const uint32_t i = *(const uint32_t *)key;
        if (i >= m->max_entries) return TAWC_ENOENT;
        value = slot(v, i);
    } else {
        const long i = find(v, key, 0);
        if (i < 0) return TAWC_ENOENT;
        value = slot(v, (uint32_t)i) + 8 + pad8(m->key_size);
    }
    return tawc_copy_to_guest(out, value, m->value_size) < 0 ? TAWC_EFAULT : 0;
}

static long update(const struct view *v, const unsigned char *key, const unsigned char *value, uint64_t flags)
{
    struct tawc_bpf_map *m = v->m;
    if (flags > BPF_EXIST) return TAWC_EINVAL;
    if (is_array(m)) {
        const uint32_t i = *(const uint32_t *)key;
        if (i >= m->max_entries) return TAWC_E2BIG;
        if (flags == BPF_NOEXIST) return TAWC_EEXIST;
        memcpy(slot(v, i), value, m->value_size);
        return 0;
    }
    long spare;
    long i = find(v, key, &spare);
    if (i >= 0 && flags == BPF_NOEXIST) return TAWC_EEXIST;
    if (i < 0 && flags == BPF_EXIST) return TAWC_ENOENT;
    if (i < 0) {
        if (spare < 0) return TAWC_E2BIG;
        i = spare;
        memcpy(slot(v, (uint32_t)i) + 8, key, m->key_size);
        *(uint32_t *)slot(v, (uint32_t)i) = 1;
        if ((uint32_t)i >= m->slots) m->slots = (uint32_t)i + 1;
    }
    memcpy(slot(v, (uint32_t)i) + 8 + pad8(m->key_size), value, m->value_size);
    return 0;
}

static long next_key(const struct view *v, const unsigned char *key, void *out)
{
    const struct tawc_bpf_map *m = v->m;
    if (is_array(m)) {
        const uint32_t i = key ? *(const uint32_t *)key : UINT32_MAX;
        const uint32_t next = i >= m->max_entries ? 0 : i + 1;
        if (next >= m->max_entries) return TAWC_ENOENT;
        return tawc_copy_to_guest(out, &next, sizeof next) < 0 ? TAWC_EFAULT : 0;
    }
    /* As in the kernel, a key that is gone starts over */
    const long at = key ? find(v, key, 0) : -1;
    for (uint32_t i = (uint32_t)(at + 1); i < m->slots && i < m->max_entries; ++i) {
        const unsigned char *s = slot(v, i);
        if (*(const uint32_t *)s) return tawc_copy_to_guest(out, s + 8, m->key_size) < 0 ? TAWC_EFAULT : 0;
    }
    return TAWC_ENOENT;
}

static long map_op(long cmd, int fd, uint64_t gkey, uint64_t gvalue, uint64_t flags)
{
    /* keys and values start with a u32 or u64 of the guest's structs */
    TAWCROOT_PATH_SCRATCH_AUTO(scratch);
    unsigned char *key = (unsigned char *)scratch->buf[0], *value = key + pad8(MAX_KEY);
    struct view v;
    long e = view_open(fd, cmd == BPF_MAP_UPDATE_ELEM || cmd == BPF_MAP_DELETE_ELEM, &v);
    if (e < 0) return e;
    if ((gkey || cmd != BPF_MAP_GET_NEXT_KEY) &&
        tawc_copy_from_guest(key, v.m->key_size, (const void *)(uintptr_t)gkey) < 0) {
        e = TAWC_EFAULT;
    } else if (cmd == BPF_MAP_LOOKUP_ELEM) {
        e = lookup(&v, key, (void *)(uintptr_t)gvalue);
    } else if (cmd == BPF_MAP_GET_NEXT_KEY) {
        e = next_key(&v, gkey ? key : 0, (void *)(uintptr_t)gvalue);
    } else if (cmd == BPF_MAP_UPDATE_ELEM) {
        e = tawc_copy_from_guest(value, v.m->value_size, (const void *)(uintptr_t)gvalue) < 0
            ? TAWC_EFAULT : update(&v, key, value, flags);
    } else if (is_array(v.m)) {
        e = TAWC_EINVAL;
    } else {
        const long i = find(&v, key, 0);
        if (i < 0) e = TAWC_ENOENT;
        else *(uint32_t *)slot(&v, (uint32_t)i) = 0;
    }
    view_close(&v);
    return e;
}

static long obj_get(uint64_t gpath, uint32_t flags)
{
    TAWCROOT_PATH_SCRATCH_AUTO(scratch);
    char *path = scratch->buf[0], *suffix = scratch->buf[1];
    long e = tawc_copy_string_from_guest(path, TAWCROOT_PATH_SCRATCH_SIZE, (const void *)(uintptr_t)gpath);
    if (e < 0) return e;
    tawcroot_path_result r = tawcroot_path_translate(path, suffix, TAWCROOT_PATH_SCRATCH_SIZE,
        TAWCROOT_PATH_FOLLOW, TAWCROOT_PATH_INTENT_READ);
    if (r.err) return r.err;
    const int mode = flags & BPF_F_RDONLY ? O_RDONLY : flags & BPF_F_WRONLY ? O_WRONLY : O_RDWR;
    long fd = tawc_openat(r.base_fd, *suffix ? suffix : ".", mode | O_CLOEXEC, 0);
    if (fd < 0) return fd;
    /* a write-only fd cannot be read: checked when it is used */
    struct tawc_bpf_map h;
    if (mode != O_WRONLY && (e = header((int)fd, &h)) < 0) { tawc_close((int)fd); return e; }
    return fd;
}

static long obj_info(uint32_t fd, uint32_t len, uint64_t ginfo, long attr)
{
    struct tawc_bpf_map h;
    long e = header((int)fd, &h);
    if (e < 0) return e;
    struct stat st;
    e = TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0);
    if (e < 0) return e;
    struct { uint32_t type, id, key_size, value_size, max_entries, map_flags; } info = {
        h.type, (uint32_t)st.st_ino, h.key_size, h.value_size, h.max_entries, h.flags };
    if (len > sizeof info) len = sizeof info;
    if (tawc_copy_to_guest((void *)(uintptr_t)ginfo, &info, len) < 0 ||
        tawc_copy_to_guest((void *)(uintptr_t)(attr + 4), &len, sizeof len) < 0) return TAWC_EFAULT;
    return 0;
}

static long handle_bpf(const tawcroot_syscall_args *a, ucontext_t *uc)
{
    (void)uc;
    if (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION)) return TAWC_EPERM;
    /* The head of union bpf_attr, for the commands below */
    union {
        struct { uint32_t fd, pad; uint64_t key, value, flags; } elem;
        struct { uint64_t path; uint32_t fd, flags; } obj;
        struct { uint32_t fd, len; uint64_t info; } info;
    } attr;
    memset(&attr, 0, sizeof attr);
    const size_t len = (size_t)a->c < sizeof attr ? (size_t)a->c : sizeof attr;
    switch (a->a) {
    case BPF_MAP_LOOKUP_ELEM:
    case BPF_MAP_UPDATE_ELEM:
    case BPF_MAP_DELETE_ELEM:
    case BPF_MAP_GET_NEXT_KEY:
    case BPF_OBJ_GET:
    case BPF_OBJ_GET_INFO_BY_FD:
        break;
    default:
        return TAWC_EPERM;
    }
    if (tawc_copy_from_guest(&attr, len, (const void *)(uintptr_t)a->b) < 0) return TAWC_EFAULT;
    if (a->a == BPF_OBJ_GET) return obj_get(attr.obj.path, attr.obj.flags);
    if (a->a == BPF_OBJ_GET_INFO_BY_FD) return obj_info(attr.info.fd, attr.info.len, attr.info.info, a->b);
    return map_op(a->a, (int)attr.elem.fd, attr.elem.key, attr.elem.value, attr.elem.flags);
}

void tawcroot_bpf_register(void)
{
    tawcroot_dispatch_install(__NR_bpf, handle_bpf);
}
